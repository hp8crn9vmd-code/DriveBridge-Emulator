"""Socket helpers from HSD's desktop receiver, with Android playback supplied separately."""
import asyncio
import socket


async def send(writer, data):
    writer.write(data)
    await asyncio.wait_for(writer.drain(), 5)


class Listener:
    """A one-peer listener. Close unsolicited sockets, including queued duplicates."""
    def __init__(self, address, peer=None):
        self.address, self.peer = address, peer
        self.arrival = asyncio.get_running_loop().create_future()

    async def open(self, stack, port=0):
        def accepted(reader, writer):
            ip = writer.get_extra_info("peername")[0]
            if self.arrival.done() or (self.peer is not None and self.peer != ip):
                writer.close()
                return
            stack.callback(writer.close)
            self.arrival.set_result((reader, writer))
        server = await asyncio.start_server(accepted, self.address, port, family=socket.AF_INET, backlog=2)
        stack.callback(server.close)
        self.port = server.sockets[0].getsockname()[1]
        return self
