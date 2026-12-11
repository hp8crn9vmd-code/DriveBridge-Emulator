"""Android adapters for the Apache-licensed HSD CarLife receiver."""
from collections import deque
import socket
import threading
import time

from hu_lab.audio import PcmFormat, MEDIA_INIT, MEDIA_DATA, MEDIA_PAUSE, MEDIA_RESUME, MEDIA_STOP
from hu_lab.audio import TTS_INIT, TTS_DATA, TTS_STOP
from hu_lab.cluster import DesktopClusterSession
from hu_lab.honda_reference import HondaReferenceSession
from hu_lab.protocol import (CMD, VR, FrameParser, Packet, ProtocolError, HUSession, VIDEO, VIDEO_DATA,
                             VIDEO_HEARTBEAT, TOUCH, HARD_KEY, protobuf)
from hu_lab.touch import TouchFrame, TouchTracker, Pointer, encode_touch, CANCEL, MOVE
from hu_lab.wireless import TCP6Stream, discover_phones


class BasicSession(DesktopClusterSession, HUSession):
    pass


class HondaSession(DesktopClusterSession, HondaReferenceSession):
    profile = "DESKTOP_V2_CURRENT_SERVICES"

    def __init__(self, width, height, fps):
        super().__init__(width, height, fps, protocol_major=2, subscribe_ids=(0, 1, 2),
                         allow_mode_fallback=True)
        self.wire_fps = fps
        # The upstream reference session records an event per feature request.
        self.reference_events = deque(maxlen=64)


AUDIO = {
    MEDIA_INIT: (3, "init"), MEDIA_DATA: (3, "data"), MEDIA_STOP: (3, "stop"),
    MEDIA_PAUSE: (3, "pause"), MEDIA_RESUME: (3, "resume"),
    TTS_INIT: (4, "init"), TTS_DATA: (4, "data"), TTS_STOP: (4, "stop"),
    0x50002: (5, "init"), 0x50003: (5, "data"), 0x50004: (5, "stop"),
}


def android_bytes(data):
    try:
        return bytes(data)
    except ValueError:
        return bytes(value & 0xff for value in data)


class UsbStream:
    def __init__(self, port):
        self.port = port
        self.first = True

    def recv(self, size):
        data = self.port.read(min(size, 16384), 80)
        if data is None:
            return b""
        if not len(data):
            raise socket.timeout()
        return android_bytes(data)

    def sendall(self, data):
        # The phone accessory reads the outer header and the body separately.
        self.port.write(data, 6000 if self.first else 2000)
        self.first = False

    def close(self):
        self.port.close()


def nearby_phones():
    return [phone.host for phone in discover_phones(timeout=4)]


class Receiver:
    def __init__(self, sink, width, height, fps, honda, touch_profile,
                 version="", channel="", cuid="", registration="", require_encryption=False):
        self.sink = sink
        self.auth_error = ()
        self.advanced = bool(version)
        if self.advanced:
            from hu_lab.modern import AuthError, ModernSession, VERSIONS, load_oem_registration
            self.auth_error = AuthError
            self.session = ModernSession(width, height, fps, version=VERSIONS["carlife-" + version],
                    channel=channel, cuid=cuid, multitouch=touch_profile != "LEGACY_SINGLE", theme=0,
                    allow_mode_fallback=True, require_encryption=require_encryption,
                    registration=load_oem_registration(registration, channel))
        else:
            self.session = (HondaSession(width, height, fps) if honda else
                            BasicSession(width, height, fps, allow_mode_fallback=True))
        self.mic_active = False
        self.mic_timestamp = 0
        self.touch_profile = touch_profile
        self.touch_tracker = TouchTracker()
        self.commands = deque()
        self.command_lock = threading.Lock()
        self.stream = None
        self.stopped = threading.Event()
        self.fatal_input_overflow = False
        self.cluster_revision = -1
        self.frames = 0
        self.video_bytes = 0
        self.audio_packets = 0

    def enqueue(self, command):
        if self.stopped.is_set():
            return
        with self.command_lock:
            is_move = command[0:2] == ("touch", MOVE)
            if is_move and self.commands and self.commands[-1][0:2] == ("touch", MOVE):
                self.commands[-1] = command
            elif len(self.commands) < 64:
                self.commands.append(command)
            elif not is_move:
                self.fatal_input_overflow = True

    def touch(self, action, index, ids, xs, ys):
        self.enqueue(("touch", action, index, tuple(ids), tuple(xs), tuple(ys)))

    def key(self, code):
        self.enqueue(("key", code))

    def reset(self):
        self.enqueue(("reset",))

    def cancel_touch(self):
        self.enqueue(("cancel",))

    def stop(self):
        self.stopped.set()
        stream = self.stream
        if stream:
            stream.close()

    def run_wifi(self, host):
        self.run(lambda: TCP6Stream.connect(host, try_update=True) if self.advanced
                 else TCP6Stream.connect(host), True)

    def run_usb(self, port):
        self.run(lambda: UsbStream(port), False)

    def run(self, open_stream, wifi):
        message = ""
        try:
            self.stream = open_stream()
            if self.stopped.is_set():
                return
            if wifi:
                self.stream.settimeout(.04)
            parser = FrameParser()
            started = time.monotonic()
            deadline = started + 10
            next_heartbeat = started + 1
            next_stats = started + 1
            for packet in self.session.start():
                self.send(packet)
            self.sink.stage("negotiating")
            while not self.stopped.is_set():
                now = time.monotonic()
                if self.session.state in ("WAIT_VERSION", "WAIT_INIT") and now >= deadline:
                    raise TimeoutError("CarLife: version or video negotiation timed out")
                if self.advanced:
                    self.session.check_deadline()
                before_commands = self.session.state
                self.flush_commands()
                if self.session.state != before_commands and self.session.state == "WAIT_INIT":
                    deadline = time.monotonic() + 10
                if self.mic_active:
                    self.flush_microphone()
                if now >= next_heartbeat and (wifi or self.advanced) and self.session.state in (
                        ("WAIT_AUTH", "WAIT_INIT", "STREAMING") if self.advanced else ("STREAMING",)):
                    self.send(Packet(VIDEO, VIDEO_HEARTBEAT))
                    next_heartbeat = now + 1
                if self.session.state == "STREAMING" and now >= next_stats:
                    self.sink.stats(self.frames, self.video_bytes, self.audio_packets)
                    next_stats = now + 1
                try:
                    data = self.stream.recv(65536)
                except socket.timeout:
                    continue
                if not data:
                    parser.eof()
                    message = "CarLife peer disconnected"
                    break
                for packet in parser.feed(data):
                    before = self.session.state
                    if self.advanced:
                        packet = self.session.crypto.transform(packet, outbound=False)
                    try:
                        replies = self.session.receive(packet)
                    except self.auth_error as error:
                        if error.reply is not None:
                            try:
                                self.send(error.reply)
                            except (OSError, ProtocolError):
                                pass
                        raise
                    for reply in replies:
                        self.send(reply)
                    if self.session.state != before:
                        deadline = time.monotonic() + 10
                        if self.session.state == "STREAMING":
                            video = self.session.accepted
                            self.sink.videoMode(video["width"], video["height"], video["fps"])
                            self.sink.stage("streaming")
                    self.consume(packet)
        except Exception as error:
            if not self.stopped.is_set():
                message = str(error) or type(error).__name__
        finally:
            self.stopped.set()
            if self.mic_active:
                self.sink.stopMicrophone()
            if self.stream:
                self.stream.close()
                self.stream = None
            self.sink.finished(message)

    def send(self, packet):
        if self.advanced:
            packet = self.session.crypto.transform(packet, outbound=True)
        self.stream.sendall(packet.encode())

    def flush_microphone(self):
        for _ in range(8):
            data = self.sink.microphonePacket()
            if data is None or not len(data):
                break
            pcm = android_bytes(data)
            self.send(Packet(VR, 0x58001, pcm, self.mic_timestamp))
            self.mic_timestamp += len(pcm) // 32

    def flush_commands(self):
        with self.command_lock:
            if self.fatal_input_overflow:
                raise ProtocolError("CarLife input queue overflow")
            pending = tuple(self.commands)
            self.commands.clear()
        if self.session.state != "STREAMING":
            return
        for command in pending:
            kind, *args = command
            if kind == "key":
                self.send(Packet(TOUCH, HARD_KEY, protobuf(f1=args[0])))
            elif kind == "cancel":
                self.finish_gesture()
            elif kind == "reset":
                self.finish_gesture()
                for packet in self.session.reset():
                    self.send(packet)
            else:
                action, index, ids, xs, ys = args
                frame = TouchFrame(action, tuple(Pointer(*p) for p in zip(ids, xs, ys)), index)
                try:
                    wire = encode_touch(frame, self.touch_profile)
                    self.touch_tracker.accept(frame)
                except ProtocolError:
                    # Drop incomplete gestures caused by a surface/lifecycle transition.
                    self.finish_gesture()
                    continue
                self.send(wire)

    def finish_gesture(self):
        if self.touch_tracker.active:
            cancel = TouchFrame(CANCEL, self.touch_tracker.active)
            self.touch_tracker.accept(cancel)
            self.send(encode_touch(cancel, self.touch_profile))

    def consume(self, packet):
        if packet.message == 0x10024 and self.session.state == "STREAMING":
            if not self.mic_active:
                self.mic_timestamp = 0
            self.mic_active = self.sink.startMicrophone()
            return
        if packet.message == 0x10023 and self.mic_active:
            self.mic_active = False
            self.sink.stopMicrophone()
            return
        if packet.message == VIDEO_DATA and packet.payload and self.session.state == "STREAMING":
            self.frames += 1
            self.video_bytes += len(packet.payload)
            self.sink.video(packet.payload, packet.timestamp)
        action = AUDIO.get(packet.message)
        if action:
            stream, kind = action
            if kind == "init":
                try:
                    fmt = PcmFormat.parse(packet.payload)
                except ProtocolError:
                    self.sink.audioControl(stream, "stop")
                    return
                self.sink.audioMode(stream, fmt.sample_rate, fmt.channels, fmt.bits)
            elif kind == "data":
                self.audio_packets += 1
                self.sink.audio(stream, packet.payload)
            else:
                self.sink.audioControl(stream, kind)
        if packet.channel != CMD:
            return
        snapshot = self.session.cluster.snapshot()
        if snapshot["revision"] != self.cluster_revision:
            self.cluster_revision = snapshot["revision"]
            nav, music = snapshot["navigation"] or {}, snapshot["music"] or {}
            self.sink.cluster(nav.get("road", ""), nav.get("distance_m") or 0,
                              music.get("title", ""), music.get("artist", ""),
                              nav.get("icon", b""), music.get("artwork", b""))
