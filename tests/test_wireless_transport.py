"""Real localhost sockets exercise the optional CarLife channel contract."""
from contextlib import ExitStack
import socket
import unittest

from hu_lab.protocol import CMD, UPDATE, VIDEO, VIDEO_DATA, FrameParser, Packet
from hu_lab.wireless import CHANNEL_PORTS, TCP6Stream


class WirelessTransportTest(unittest.TestCase):
    def test_optional_update_eof_does_not_cancel_video(self):
        with ExitStack() as stack:
            listeners = {}
            for channel in (*CHANNEL_PORTS, UPDATE):
                listener = stack.enter_context(socket.socket())
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                listener.settimeout(2)
                listeners[channel] = listener
            ports = {channel: s.getsockname()[1] for channel, s in listeners.items()}
            stream = TCP6Stream.connect("127.0.0.1", ports=ports, try_update=True)
            stack.callback(stream.close)
            peers = {channel: stack.enter_context(s.accept()[0]) for channel, s in listeners.items()}
            peers[UPDATE].close()
            # No data is available on mandatory channels yet. The receive timeout
            # should pass normally after discarding the closed auxiliary channel.
            stream.settimeout(.04)
            with self.assertRaises(socket.timeout):
                stream.recv(65536)
            picture = Packet(VIDEO, VIDEO_DATA, b"picture", 200)
            peers[VIDEO].sendall(picture.encode()[8:])
            self.assertEqual([picture], FrameParser().feed(stream.recv(65536)))
            self.assertFalse(stream.closed.is_set())

    def test_mandatory_video_read_deadline_does_not_change_write_timeout(self):
        with ExitStack() as stack:
            listeners = {}
            for channel in CHANNEL_PORTS:
                listener = stack.enter_context(socket.socket())
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                listeners[channel] = listener
            ports = {channel: s.getsockname()[1] for channel, s in listeners.items()}
            stream = TCP6Stream.connect("127.0.0.1", ports=ports)
            stack.callback(stream.close)
            write_timeout = stream.sockets[CMD].gettimeout()
            stream.settimeout(.04)
            self.assertEqual(write_timeout, stream.sockets[CMD].gettimeout())


if __name__ == "__main__":
    unittest.main()
