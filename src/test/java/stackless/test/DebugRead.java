package stackless.test;

import stackless.internal.ClassReader;
import stackless.internal.StacklessSupport;

public class DebugRead
{
    public static void main(String[] args) throws Exception
    {
        Class<?> c = Class.forName(args[0]);
        byte[] b = StacklessSupport.bytecode(c);
        System.out.println("bytes=" + b.length + " magic=" + Integer.toHexString(
            ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF)));
        System.out.println("minor=" + (((b[4] & 0xFF) << 8) | (b[5] & 0xFF))
            + " major=" + (((b[6] & 0xFF) << 8) | (b[7] & 0xFF))
            + " cpCount=" + (((b[8] & 0xFF) << 8) | (b[9] & 0xFF)));
        int p = 10;
        int count = ((b[8] & 0xFF) << 8) | (b[9] & 0xFF);
        for(int i = 1; i < count; i++)
        {
            int tag = b[p] & 0xFF;
            int start = p;
            p++;
            switch(tag)
            {
                case 1:
                {
                    int len = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
                    p += 2 + len;
                    break;
                }
                case 3:
                case 4:
                case 9:
                case 10:
                case 11:
                case 12:
                case 17:
                case 18:
                    p += 4;
                    break;
                case 5:
                case 6:
                    p += 8;
                    i++;
                    break;
                case 7:
                case 8:
                case 16:
                case 19:
                case 20:
                    p += 2;
                    break;
                case 15:
                    p += 3;
                    break;
                default:
                    System.out.println("BAD TAG " + tag + " at index " + i + " offset " + start);
                    return;
            }
            if(i < 12)
                System.out.println("  cp[" + i + "] tag=" + tag + " at " + start);
        }
        System.out.println("after cp p=" + p + " access=" + (((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF))
            + " this=" + (((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF)));
        ClassReader cr = ClassReader.read(b);
        System.out.println("name=" + cr.name + " super=" + cr.superName + " major=" + cr.majorVersion);
    }
}
