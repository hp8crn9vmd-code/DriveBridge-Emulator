"""Connect the HSD WeLink A1 and EasyConnection receivers to Android."""
import asyncio
from contextlib import ExitStack
from pathlib import Path
import re
import time
from types import SimpleNamespace

from hu_lab import carbit_receiver, welink_receiver
from hu_lab.h264 import parse_sps
from hu_lab.touch import DOWN, UP, MOVE, POINTER_DOWN, POINTER_UP, CANCEL
from android_receiver import UsbStream


class BulkStream(UsbStream):
    def write_accessory_record(self, header, body):
        self.port.writeRecord(header, body, 2000)


class Alternate:
    def __init__(self, sink, width, height, fps, profile, touch_profile, library="", store=""):
        self.sink = sink
        self.config = SimpleNamespace(width=width, height=height, fps=fps, host="", prefix_length=24)
        self.session = SimpleNamespace(width=width, height=height, state="CONNECTING")
        self.profile = profile
        self.single = profile == "hicar" or touch_profile == "LEGACY_SINGLE"
        self.hicar_library = library
        self.pairing_dir = Path(store) if store else None
        self.peer = None
        self.state_since = time.monotonic()
        self.sock = self.loop = self.task = self.input_handler = None
        self.running = True
        self.failure = ""
        self.contacts = {}
        self.formats = {}
        self.frames = self.byte_count = self.audio_packets = 0
        self.next_stats = 0

    def run_usb(self, port):
        self.sock = BulkStream(port)
        self.run()

    def run_wifi(self, address):
        host, _, prefix = address.partition("/")
        self.config.host = host
        self.config.prefix_length = int(prefix or "24")
        self.run()

    def run(self):
        message = ""
        try:
            if self.running:
                asyncio.run(self.receive())
        except asyncio.CancelledError:
            pass
        except BaseExceptionGroup as errors:
            if self.running:
                message = str(errors.exceptions[0])
        except Exception as error:
            if self.running:
                message = str(error)
        finally:
            self.running = False
            if self.sock is not None:
                self.sock.close()
            self.sink.finished(self.failure or message)

    async def receive(self):
        self.loop = asyncio.get_running_loop()
        self.task = asyncio.current_task()
        self.inputs = asyncio.Queue(64)
        if self.profile == "hicar":
            from hu_lab.hicar import receiver
        else:
            receiver = carbit_receiver if self.profile == "carbit" else welink_receiver
        with ExitStack() as self.resources:
            tasks = (asyncio.create_task(receiver.run(self)), asyncio.create_task(self.send_inputs()))
            try:
                done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                for item in done:
                    item.result()
            finally:
                for item in tasks:
                    item.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)

    async def send_inputs(self):
        while True:
            try:
                events = await asyncio.wait_for(self.inputs.get(), 1)
            except TimeoutError:
                if self.session.state == "WAIT_VIDEO" and time.monotonic() - self.state_since > 45:
                    raise TimeoutError("No H.264 video reached the receiver")
                continue
            if self.input_handler:
                await self.input_handler(events)

    def stop(self):
        self.running = False
        if self.sock:
            self.sock.close()
        if self.loop and self.task:
            try:
                self.loop.call_soon_threadsafe(self.task.cancel)
            except RuntimeError:
                pass

    def stage(self, state, detail):
        self.session.state = state
        self.state_since = time.monotonic()
        self.sink.stage({"STREAMING": "streaming", "WAIT_PHONE": "wait_phone"}.get(state, "negotiating"))

    def accept_mode(self, width, height):
        if (width, height) != (self.session.width, self.session.height):
            self.session.width, self.session.height = width, height
            self.sink.videoMode(width, height, self.config.fps)

    def video(self, payload):
        if not payload or len(payload) > 4 * 1024 * 1024:
            raise ValueError("H.264 picture exceeds the receiver limit")
        for nal in re.split(rb"\x00\x00(?:\x00)?\x01", payload)[1:]:
            if nal and nal[0] & 31 == 7:
                if len(nal) > 65536:
                    raise ValueError("H.264 parameter set exceeds the receiver limit")
                sps = parse_sps(nal[1:])
                if max(sps["coded_width"], sps["coded_height"]) > 4096:
                    raise ValueError("H.264 resolution exceeds the receiver limit")
                self.accept_mode(sps["display_width"], sps["display_height"])
        if self.session.state != "STREAMING":
            self.sink.videoMode(self.session.width, self.session.height, self.config.fps)
            self.stage("STREAMING", "")
        self.frames += 1
        self.byte_count += len(payload)
        self.sink.video(payload, 0)
        now = time.monotonic()
        if now >= self.next_stats:
            self.sink.stats(self.frames, self.byte_count, self.audio_packets)
            self.next_stats = now + 1

    def pcm(self, data, rate, channels, lane):
        if self.formats.get(lane) != (rate, channels):
            self.formats[lane] = rate, channels
            self.sink.audioMode(lane, rate, channels, 16)
        self.audio_packets += 1
        self.sink.audio(lane, data)

    def aac(self, data, rate, channels):
        self.audio_packets += 1
        self.sink.aac(data, rate, channels)

    def verify_carbit(self, key, signature, expected):
        return self.sink.verifyCarbit(key, signature, expected)

    def enqueue(self, events):
        if not self.running or self.session.state != "STREAMING" or not self.loop:
            return

        def offer():
            if not self.inputs.full():
                self.inputs.put_nowait(events)
            elif any(event[0] != "move" for event in events):
                self.failure = "Projection input queue overflow"
                self.stop()

        try:
            self.loop.call_soon_threadsafe(offer)
        except RuntimeError:
            pass

    def touch(self, action, index, ids, xs, ys):
        if action == CANCEL:
            self.cancel_touch()
            return
        if self.single and len(ids) > 1 or action not in (DOWN, UP, MOVE, POINTER_DOWN, POINTER_UP):
            return
        points = list(zip(ids, xs, ys))
        if action != MOVE:
            points = [points[index]]
        name = {DOWN: "down", POINTER_DOWN: "down", UP: "up", POINTER_UP: "up", MOVE: "move"}[action]
        events = []
        for slot, x, y in points:
            if name == "up":
                self.contacts.pop(slot, None)
            else:
                self.contacts[slot] = (x, y)
            events.append((name, slot, x, y))
        self.enqueue(events)

    def cancel_touch(self):
        if self.contacts:
            self.enqueue([("up", slot, *coords) for slot, coords in self.contacts.items()])
            self.contacts.clear()

    def key(self, code):
        if self.profile in ("welink", "hicar") and code in (1, 14):
            self.enqueue([("key", "home" if code == 1 else "back")])
