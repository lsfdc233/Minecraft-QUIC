package top.lsfstudio.quic.connection;

import io.netty.buffer.ByteBuf;

/** Minimal unsigned LEB128 reader for the two VarInts that sit in Minecraft wire frames. */
final class VarInts {
    record Read(int value, int nextOffset) {
    }

    private VarInts() {
    }

    static void write(ByteBuf buffer, int value) {
        while ((value & ~0x7F) != 0) {
            buffer.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        buffer.writeByte(value);
    }

    static Read read(byte[] data, int offset, int limit) {
        int value = 0;
        for (int i = 0; i < 5; i++) {
            int index = offset + i;
            if (index >= limit) {
                throw new IllegalArgumentException("truncated VarInt");
            }
            int b = data[index] & 0xFF;
            value |= (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                return new Read(value, index + 1);
            }
        }
        throw new IllegalArgumentException("VarInt is longer than 5 bytes");
    }
}