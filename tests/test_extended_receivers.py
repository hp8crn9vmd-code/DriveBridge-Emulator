"""Host regression checks for consent, HID encoding and real cipher negotiation."""
import base64
import struct
import unittest

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import padding

from android_receiver import Receiver
from hu_lab.hicar.audio_media import Audio
from hu_lab.hicar.cipher import Cipher
from hu_lab.keyboard_reports import KeyboardInputError, packed_reports
from hu_lab.modern import ContentEncryption
from hu_lab.protocol import CMD, VR, Packet, protobuf


class MicrophoneSink:
    def __init__(self):
        self.allowed = False
        self.stop_count = 0
        self.frames = []

    def startMicrophone(self):
        return self.allowed

    def stopMicrophone(self):
        self.stop_count += 1

    def microphonePacket(self):
        return self.frames.pop(0) if self.frames else None


class ExtendedReceiversTest(unittest.TestCase):
    def test_microphone_requires_consent_and_sends_ordered_pcm_after_remote_request(self):
        sink = MicrophoneSink()
        receiver = Receiver(sink, 1280, 720, 30, True, "LEGACY_DUAL")
        receiver.session.state = "STREAMING"
        sent = []
        receiver.send = sent.append
        receiver.consume(Packet(CMD, 0x10024))
        self.assertFalse(receiver.mic_active)

        sink.allowed = True
        sink.frames = [b"\x00\xff" * 320, b"\xff\x00" * 320]
        receiver.consume(Packet(CMD, 0x10024))
        self.assertTrue(receiver.mic_active)
        receiver.flush_microphone()
        self.assertEqual([(VR, 0x58001, 0), (VR, 0x58001, 20)],
                         [(p.channel, p.message, p.timestamp) for p in sent])
        receiver.consume(Packet(CMD, 0x10023))
        self.assertFalse(receiver.mic_active)
        self.assertEqual(1, sink.stop_count)

    def test_aoa_keyboard_reports_validate_the_entire_batch(self):
        reports = packed_reports("aA\r\n", "us")
        self.assertEqual(24, len(reports))
        self.assertEqual(bytes([0, 0, 4]), reports[:3])
        self.assertEqual(bytes([2, 0, 4]), reports[8:11])
        self.assertEqual(0x28, reports[18])
        with self.assertRaises(KeyboardInputError):
            packed_reports("a🚗", "us")

    def test_carlife_wraps_session_key_and_round_trips_encrypted_media(self):
        crypto = ContentEncryption()
        public = serialization.load_der_public_key(base64.b64decode(crypto.public_key()))
        wrapped = public.encrypt(b"\x19" * 16, padding.PKCS1v15())
        crypto.accept_key(protobuf(f1=base64.b64encode(wrapped)))
        crypto.activate()
        original = Packet(VR, 0x58001, b"test media", 55)
        protected = crypto.transform(original, outbound=True)
        self.assertNotEqual(original.payload, protected.payload)
        self.assertEqual(original, crypto.transform(protected, outbound=False))

    def test_hicar_routes_encrypted_aac_with_adts_metadata(self):
        encoder = Cipher(bytes(range(16)), 65536)
        audio = Audio()
        adts = bytes.fromhex("fff14c80011ffc") + b"\x01"
        rtp = struct.pack("!BBHII", 0x80, 96, 1, 300, 4) + adts
        encrypted = encoder.encrypt(rtp)
        records = audio.receive(encoder.decrypt(encrypted))
        self.assertEqual(1, len(records))
        self.assertEqual(adts, records[0]["data"])
        self.assertEqual((48000, 2), (records[0]["rate"], records[0]["channels"]))
        self.assertEqual([], audio.receive(rtp))
        encoder.close()


if __name__ == "__main__":
    unittest.main()
