package stackless.internal;

/** A growable byte buffer used by {@link ClassWriter}. */
final class ByteOut
{
    private byte[] buf = new byte[4096];
    private int len;

    int size()
    {
        return len;
    }

    void u1(int v)
    {
        ensure(1);
        buf[len++] = (byte) v;
    }

    void u2(int v)
    {
        ensure(2);
        buf[len++] = (byte) (v >>> 8);
        buf[len++] = (byte) v;
    }

    void u4(int v)
    {
        ensure(4);
        buf[len++] = (byte) (v >>> 24);
        buf[len++] = (byte) (v >>> 16);
        buf[len++] = (byte) (v >>> 8);
        buf[len++] = (byte) v;
    }

    void putShortAt(int pos, int v)
    {
        buf[pos] = (byte) (v >>> 8);
        buf[pos + 1] = (byte) v;
    }

    void bytes(byte[] b)
    {
        ensure(b.length);
        System.arraycopy(b, 0, buf, len, b.length);
        len += b.length;
    }

    void append(ByteOut other)
    {
        ensure(other.len);
        System.arraycopy(other.buf, 0, buf, len, other.len);
        len += other.len;
    }

    byte[] toByteArray()
    {
        byte[] out = new byte[len];
        System.arraycopy(buf, 0, out, 0, len);
        return out;
    }

    private void ensure(int extra)
    {
        if(len + extra > buf.length)
        {
            byte[] n = new byte[Math.max(buf.length * 2, len + extra)];
            System.arraycopy(buf, 0, n, 0, len);
            buf = n;
        }
    }
}
