"""Loopback and fake-device checks for the Android receiver adapters."""
from contextlib import ExitStack
import socket
import threading
import time
import unittest
from unittest.mock import patch

from android_alternate import Alternate, BulkStream
from android_receiver import Receiver
from hu_lab.audio import MEDIA_INIT, MEDIA_DATA
from hu_lab.protocol import (CMD, MEDIA, TOUCH, VIDEO, FrameParser, Packet, protobuf, fields,
                             HU_VERSION, HU_INFO, VERSION_MATCH, VIDEO_INIT, VIDEO_INIT_DONE,
                             VIDEO_START, VIDEO_DATA, TOUCH_ACTION)
from hu_lab.wireless import CHANNEL_PORTS, InnerChannelParser, TCP6Stream


class Sink:
    def __init__(self):
        self.events = []
        self.picture = threading.Event()

    def __getattr__(self, name):
        def receive(*values):
            self.events.append((name, *values))
            if name == "video":
                self.picture.set()
        return receive


def packets(sock, channel, count):
    parser = InnerChannelParser(channel)
    mux = FrameParser()
    result = []
    sock.settimeout(5)
    while len(result) < count:
        data = sock.recv(65536)
        if not data:
            raise AssertionError("Peer hung up before sending expected packets")
        for wire in parser.feed(data):
            result.extend(mux.feed(wire))
    return result


class AndroidReceiverTest(unittest.TestCase):
    def test_wifi_video_audio_touch_and_stop_over_six_live_sockets(self):
        with ExitStack() as stack:
            listeners = {}
            for channel in CHANNEL_PORTS:
                server = stack.enter_context(socket.socket())
                server.bind(("127.0.0.1", 0))
                server.listen(1)
                server.settimeout(5)
                listeners[channel] = server

            ports = {channel: s.getsockname()[1] for channel, s in listeners.items()}
            connect = TCP6Stream.connect
            sink = Sink()
            receiver = Receiver(sink, 1280, 720, 30, False, "LEGACY_SINGLE")
            with patch.object(TCP6Stream, "connect", side_effect=lambda host: connect(host, ports=ports)):
                worker = threading.Thread(target=receiver.run_wifi, args=("127.0.0.1",), daemon=True)
                worker.start()
                try:
                    peers = {channel: stack.enter_context(s.accept()[0]) for channel, s in listeners.items()}
                    self.assertEqual(HU_VERSION, packets(peers[CMD], CMD, 1)[0].message)
                    peers[CMD].sendall(Packet(CMD, VERSION_MATCH, protobuf(f1=1)).encode()[8:])
                    self.assertEqual([HU_INFO, VIDEO_INIT], [p.message for p in packets(peers[CMD], CMD, 2)])
                    peers[CMD].sendall(Packet(CMD, VIDEO_INIT_DONE, protobuf(f1=800, f2=480, f3=25)).encode()[8:])
                    self.assertEqual(VIDEO_START, packets(peers[CMD], CMD, 1)[0].message)
                    picture = Packet(VIDEO, VIDEO_DATA, b"sample", 123).encode()[8:]
                    peers[VIDEO].sendall(picture[:5])
                    peers[VIDEO].sendall(picture[5:])
                    self.assertTrue(sink.picture.wait(3))
                    self.assertIn(("videoMode", 800, 480, 25), sink.events)
                    self.assertIn(("video", b"sample", 123), sink.events)

                    peers[MEDIA].sendall(Packet(MEDIA, MEDIA_INIT, protobuf(f1=48000, f2=2, f3=16)).encode()[8:])
                    peers[MEDIA].sendall(Packet(MEDIA, MEDIA_DATA, b"\0" * 8).encode()[8:])
                    receiver.touch(0, 0, [0], [120], [90])
                    touch = packets(peers[TOUCH], TOUCH, 1)[0]
                    self.assertEqual(TOUCH_ACTION, touch.message)
                    self.assertEqual({1: 0, 2: 120, 3: 90}, fields(touch.payload))
                    until = time.monotonic() + 2
                    while ("audio", MEDIA, b"\0" * 8) not in sink.events and time.monotonic() < until:
                        time.sleep(0.01)
                    self.assertIn(("audioMode", MEDIA, 48000, 2, 16), sink.events)
                    self.assertIn(("audio", MEDIA, b"\0" * 8), sink.events)
                finally:
                    receiver.stop()
                    worker.join(4)
                self.assertFalse(worker.is_alive())
                self.assertIn(("finished", ""), sink.events)

    def test_honda_end_to_end_handshake_and_video(self):
        class FakeUsb:
            def __init__(self):
                self.pending = [
                    Packet(CMD, VERSION_MATCH, protobuf(f1=1)).encode(),
                    Packet(CMD, 0x10051).encode(),
                    Packet(CMD, VIDEO_INIT_DONE, protobuf(f1=1280, f2=720, f3=30)).encode(),
                    Packet(VIDEO, VIDEO_DATA, b"data", 41).encode(),
                    None,
                ]
                self.outgoing = []
            def read(self, size, timeout):
                return self.pending.pop(0)
            def write(self, packet, timeout):
                self.outgoing.append((FrameParser().feed(packet)[0].message, timeout))
            def close(self):
                pass

        port = FakeUsb()
        sink = Sink()
        Receiver(sink, 1280, 720, 30, True, "LEGACY_DUAL").run_usb(port)
        self.assertEqual((HU_VERSION, 6000), port.outgoing[0])
        self.assertIn((VIDEO_START, 2000), port.outgoing)
        self.assertIn(("video", b"data", 41), sink.events)

    def test_alternate_video_audio_and_usb_record(self):
        sink = Sink()
        alternate = Alternate(sink, 800, 480, 30, "welink", "LEGACY_DUAL")
        alternate.video(b"\0\0\0\1\x65\x88")
        alternate.pcm(b"\0\0", 48000, 1, 4)
        alternate.pcm(b"\0\0", 48000, 1, 4)
        self.assertIn(("stage", "streaming"), sink.events)
        self.assertEqual(1, sink.events.count(("audioMode", 4, 48000, 1, 16)))

        class FakeUsb:
            def writeRecord(self, *args):
                self.last = args

        port = FakeUsb()
        BulkStream(port).write_accessory_record(b"head", b"body")
        self.assertEqual((b"head", b"body", 2000), port.last)


if __name__ == "__main__":
    unittest.main()
