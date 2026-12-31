package stackless.internal;

import stackless.AsyncFunction;
import stackless.StacklessException;
import stackless.internal.ClassReader.MethodInfo;
import stackless.internal.ClassWriter.MethodBuilder;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns the {@code template()} method of an {@link AsyncFunction} subclass into a
 * stackless state machine.
 *
 * <p>The generated class implements {@link CoroutineMachine} and is defined next to the
 * user's class, in the same class loader and package when the JVM allows it. Inside it,
 * every local variable of {@code template()} has been hoisted into a field, every
 * {@code await} has become "store the step, hand myself back to the runner, return", and
 * the entry of {@code run()} dispatches on the stored step. The user's own instance keeps
 * living in the {@code $sl$self} field, so the coroutine object keeps its identity and
 * no constructor has to be replayed.
 *
 * <p>The machine deliberately does not extend the coroutine class: javac marks anonymous
 * classes final, and an anonymous class is the most common way to write a coroutine.
 *
 * <p>Because the state machine lives in a different class than {@code template()}, members
 * the generated class cannot legally reach (private ones, protected ones from another
 * package, package private ones when a child class loader had to be used) are routed
 * through generated bridge methods. A bridge calls a cached {@link java.lang.invoke.MethodHandle}
 * with {@code invokeExact}; the handles are resolved through {@link UnsafeAccess}, so no
 * access check - module, package or {@code --add-opens} - ever applies.
 */
public final class CoroutineTransformer
{
    private CoroutineTransformer()
    {
    }

    private static final Map<Class<?>, Class<?>> CACHE = new ConcurrentHashMap<Class<?>, Class<?>>();

    static final String MACHINE = "stackless/internal/CoroutineMachine";
    static final String RUNNER = "stackless/AsyncFunctionRunner";
    static final String BASIC_AWAIT = "stackless/BasicAwait";
    static final String FUTURE = "java/util/concurrent/CompletableFuture";
    static final String SUPPORT = "stackless/internal/StacklessSupport";

    static final String F_SELF = "$sl$self";
    static final String F_STEP = "$sl$step";
    static final String F_FUTURE = "$sl$future";
    static final String F_RUNNER = "$sl$runner";

    /**
     * The generated state machine class for {@code user}, generating it on first use.
     */
    public static Class<?> machineClass(Class<?> user)
    {
        Class<?> c = CACHE.get(user);
        if(c != null)
            return c;
        synchronized(CoroutineTransformer.class)
        {
            c = CACHE.get(user);
            if(c != null)
                return c;
            c = build(user);
            CACHE.put(user, c);
            return c;
        }
    }

    private static Class<?> build(Class<?> user)
    {
        if(!AsyncFunction.class.isAssignableFrom(user))
            throw new StacklessException(user.getName() + " is not an AsyncFunction");
        if(user.isInterface())
            throw new StacklessException("a coroutine class must not be an interface: " + user.getName());
        Method template = findTemplate(user);
        if(template == null)
            throw new StacklessException("no template() method in " + user.getName());
        if(Modifier.isStatic(template.getModifiers()) || Modifier.isAbstract(template.getModifiers())
            || Modifier.isNative(template.getModifiers()))
            throw new StacklessException("template() must be a plain instance method: " + template);
        if(template.getReturnType() == void.class)
            throw new StacklessException("template() must return a value (use AsyncFunction<Void> and return null)");

        Class<?> declaring = template.getDeclaringClass();
        ClassReader cr = ClassReader.read(StacklessSupport.bytecode(declaring));
        MethodInfo tm = cr.method("template", StacklessSupport.descriptorOf(template));
        if(tm == null)
            throw new StacklessException("cannot find the bytecode of " + template);
        SubroutineInliner.inline(tm);
        SuperTemplateInliner.inline(tm, declaring, user.getClassLoader());
        validate(tm);

        String genName = user.getName().replace('.', '/') + "$$Stackless";
        int major = Math.max(cr.majorVersion, 52);
        ClassLoader loader = user.getClassLoader();

        byte[] bytes = new Instance(user, declaring, genName, major, cr.minorVersion, loader, true)
            .transform(cr, tm);
        StacklessSupport.dump(genName, bytes);
        StacklessSupport.Defined defined = StacklessSupport.define(genName, bytes, user);
        if(!defined.sameLoader)
        {
            // package private members are unreachable from another loader, so bridge them too
            bytes = new Instance(user, declaring, genName, major, cr.minorVersion, loader, false)
                .transform(cr, tm);
            StacklessSupport.dump(genName, bytes);
            defined = StacklessSupport.define(genName, bytes, user);
        }
        return defined.clazz;
    }

    private static Method findTemplate(Class<?> user)
    {
        for(Class<?> c = user; c != null; c = c.getSuperclass())
        {
            for(Method m : c.getDeclaredMethods())
            {
                if(!m.getName().equals("template") || m.getParameterTypes().length != 0)
                    continue;
                if(m.isBridge() || m.isSynthetic())
                    continue;
                return m;
            }
        }
        return null;
    }

    private static void validate(MethodInfo tm)
    {
        if((tm.access & Opcodes.ACC_STATIC) != 0)
            throw new StacklessException("template() must not be static");
        for(Insn in : tm.insns)
        {
            switch(in.opcode)
            {
                case Opcodes.JSR:
                case Opcodes.JSR_W:
                case Opcodes.RET:
                    throw new StacklessException(
                        "template() uses jsr/ret, which could not be inlined; recompile it with a modern javac");
                default:
                    break;
            }
        }
    }

    // ------------------------------------------------------------------ one transformation

    private static final class Instance
    {
        private final Class<?> user;
        private final Class<?> declaring;
        private final String userName;
        private final String declaringName;
        private final String genName;
        private final ClassLoader loader;
        private final boolean sameLoader;
        private final ClassWriter cw;
        private final Access access;

        private final Map<String, Integer> varFields = new LinkedHashMap<String, Integer>();
        private final List<String> varFieldDescs = new ArrayList<String>();
        private final Map<String, Integer> stackFields = new LinkedHashMap<String, Integer>();
        private final List<String> stackFieldDescs = new ArrayList<String>();
        private MethodBuilder clinit;
        private boolean syncMethod;
        private int bridgeCount;
        private int handleCount;
        private int stepCounter;

        Instance(
            Class<?> user, Class<?> declaring, String genName, int major, int minor, ClassLoader loader,
            boolean sameLoader)
        {
            this.user = user;
            this.declaring = declaring;
            this.userName = user.getName().replace('.', '/');
            this.declaringName = declaring.getName().replace('.', '/');
            this.genName = genName;
            this.loader = loader;
            this.sameLoader = sameLoader;
            this.access = new Access(user, loader, sameLoader);
            this.cw = new ClassWriter(
                major, minor, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                genName, "java/lang/Object", new String[]{MACHINE}, loader);
        }

        byte[] transform(ClassReader cr, MethodInfo tm)
        {
            Analyzer.Result ar = Analyzer.analyze(
                tm.insns, tm.tryCatches, declaringName, tm.desc, false, tm.maxLocals, loader);

            syncMethod = (tm.access & Opcodes.ACC_SYNCHRONIZED) != 0;
            int awaitCount = 0;
            for(Insn in : tm.insns)
                if(ar.frames[in.index] != null && isAwaitCall(in))
                    awaitCount++;
            if(syncMethod && awaitCount > 0)
                throw new StacklessException(
                    "template() must not be synchronized: it has " + awaitCount
                        + " await site(s), and a coroutine cannot hold a monitor across a suspension point");
            for(int i = 0; i < tm.insns.size(); i++)
            {
                Insn in = tm.insns.get(i);
                if(ar.frames[i] != null && isAwaitCall(in) && ar.frames[i].monitor > 0)
                    throw new StacklessException(
                        "await inside a synchronized block in " + declaringName
                            + ".template(): a coroutine cannot hold a monitor across a suspension point");
            }
            Label[] resume = new Label[awaitCount + 1];
            for(int i = 1; i <= awaitCount; i++)
                resume[i] = new Label();

            MethodBuilder run = cw.method(Opcodes.ACC_PUBLIC, "run", "()V", 1);
            Label go = new Label(), tryStart = new Label(), tryEnd = new Label(), handler = new Label();
            Label entry = new Label(), bad = new Label();

            // a stray resumption of a finished coroutine must be a no-op
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.field(Opcodes.GETFIELD, genName, F_FUTURE, "L" + FUTURE + ";"));
            run.add(Insn.method(Opcodes.INVOKEVIRTUAL, FUTURE, "isDone", "()Z", false));
            run.add(Insn.jump(Opcodes.IFEQ, go));
            run.add(Insn.op(Opcodes.RETURN));
            run.add(go);
            run.add(tryStart);

            // dispatch on the stored step
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.field(Opcodes.GETFIELD, genName, F_STEP, "I"));
            Label[] cases = new Label[awaitCount + 1];
            cases[0] = entry;
            System.arraycopy(resume, 1, cases, 1, awaitCount);
            run.add(Insn.tableswitch(0, awaitCount, bad, cases));
            run.add(entry);
            if(syncMethod)
            {
                run.add(Insn.var(Opcodes.ALOAD, 0));
                run.add(Insn.field(Opcodes.GETFIELD, genName, F_SELF, "L" + declaringName + ";"));
                run.add(Insn.op(Opcodes.MONITORENTER));
            }

            int awaitIdx = 0;
            for(int i = 0; i < tm.insns.size(); i++)
            {
                Insn in = tm.insns.get(i);
                Analyzer.Frame f = ar.frames[i];
                if(in instanceof Label)
                {
                    run.add(in);
                    continue;
                }
                if(f == null)
                {
                    // Unreachable in the source, so it is dropped. It must not be emitted as a
                    // nop: dead code inside an exception range has no frame to merge into the
                    // handler, and the verifier rejects the whole method for it. The labels
                    // around it are kept, so every try range stays valid.
                    continue;
                }
                int op = in.opcode;
                if(Opcodes.isVarOpcode(op))
                {
                    if(in.var == 0)
                    {
                        if(op != Opcodes.ALOAD)
                            throw new StacklessException("unexpected store to local 0 in template()");
                        emitSelf(run);
                    }
                    else
                        emitVar(run, in, f);
                    continue;
                }
                switch(op)
                {
                    case Opcodes.ARETURN:
                    case Opcodes.IRETURN:
                    case Opcodes.LRETURN:
                    case Opcodes.FRETURN:
                    case Opcodes.DRETURN:
                        emitComplete(run, op);
                        break;
                    case Opcodes.INVOKESTATIC:
                        if(isAwaitCall(in))
                            emitAwait(run, in, f, resume[++awaitIdx]);
                        else
                            emitMember(run, in);
                        break;
                    case Opcodes.INVOKEVIRTUAL:
                    case Opcodes.INVOKESPECIAL:
                    case Opcodes.INVOKEINTERFACE:
                    case Opcodes.GETFIELD:
                    case Opcodes.PUTFIELD:
                    case Opcodes.GETSTATIC:
                    case Opcodes.PUTSTATIC:
                        emitMember(run, in);
                        break;
                    case Opcodes.INVOKEDYNAMIC:
                        emitIndy(run, in);
                        break;
                    default:
                        if(in.constant instanceof Consts.CDynamic)
                            run.add(Insn.ldc(rewriteDynamic((Consts.CDynamic) in.constant)));
                        else
                            run.add(in);
                        break;
                }
            }

            run.add(tryEnd);
            run.add(handler);
            emitMonitorExit(run);
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.field(Opcodes.GETFIELD, genName, F_FUTURE, "L" + FUTURE + ";"));
            run.add(Insn.op(Opcodes.SWAP));
            run.add(Insn.method(
                Opcodes.INVOKEVIRTUAL, FUTURE, "completeExceptionally", "(Ljava/lang/Throwable;)Z", false));
            run.add(Insn.op(Opcodes.POP));
            run.add(Insn.op(Opcodes.RETURN));

            run.add(bad);
            emitMonitorExit(run);
            run.add(Insn.type(Opcodes.NEW, "java/lang/IllegalStateException"));
            run.add(Insn.op(Opcodes.DUP));
            run.add(Insn.ldc("invalid coroutine step"));
            run.add(Insn.method(
                Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false));
            run.add(Insn.op(Opcodes.ATHROW));

            // the template's own handlers take precedence over the catch-all
            run.tryCatches.addAll(tm.tryCatches);
            run.tryCatches.add(new TryCatch(tryStart, tryEnd, handler, null));

            emitMachineMembers();

            for(int i = 0; i < varFieldDescs.size(); i++)
                cw.field(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC, "$sl$v" + i, varFieldDescs.get(i));
            for(int i = 0; i < stackFieldDescs.size(); i++)
                cw.field(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC, "$sl$s" + i, stackFieldDescs.get(i));
            if(clinit != null)
                clinit.add(Insn.op(Opcodes.RETURN));

            return cw.toByteArray();
        }

        /** The state fields and the CoroutineMachine methods of the generated class. */
        private void emitMachineMembers()
        {
            cw.field(Opcodes.ACC_PUBLIC, F_SELF, "L" + declaringName + ";");
            cw.field(Opcodes.ACC_PUBLIC, F_STEP, "I");
            cw.field(Opcodes.ACC_PUBLIC, F_FUTURE, "L" + FUTURE + ";");
            cw.field(Opcodes.ACC_PUBLIC, F_RUNNER, "L" + RUNNER + ";");

            // BiConsumer.accept erases to (Object, Object): the throwable argument is cast here
            MethodBuilder accept = cw.method(
                Opcodes.ACC_PUBLIC, "accept", "(Ljava/lang/Object;Ljava/lang/Object;)V", 3);
            Label failed = new Label();
            accept.add(Insn.var(Opcodes.ALOAD, 2));
            accept.add(Insn.jump(Opcodes.IFNONNULL, failed));
            accept.add(Insn.var(Opcodes.ALOAD, 0));
            accept.add(Insn.method(Opcodes.INVOKEVIRTUAL, genName, "run", "()V", false));
            accept.add(Insn.op(Opcodes.RETURN));
            accept.add(failed);
            accept.add(Insn.var(Opcodes.ALOAD, 0));
            accept.add(Insn.field(Opcodes.GETFIELD, genName, F_FUTURE, "L" + FUTURE + ";"));
            accept.add(Insn.var(Opcodes.ALOAD, 2));
            accept.add(Insn.type(Opcodes.CHECKCAST, "java/lang/Throwable"));
            accept.add(Insn.method(
                Opcodes.INVOKEVIRTUAL, FUTURE, "completeExceptionally", "(Ljava/lang/Throwable;)Z", false));
            accept.add(Insn.op(Opcodes.POP));
            accept.add(Insn.op(Opcodes.RETURN));

            MethodBuilder self = cw.method(Opcodes.ACC_PUBLIC, "self", "()Ljava/lang/Object;", 1);
            self.add(Insn.var(Opcodes.ALOAD, 0));
            self.add(Insn.field(Opcodes.GETFIELD, genName, F_SELF, "L" + declaringName + ";"));
            self.add(Insn.op(Opcodes.ARETURN));

            MethodBuilder step = cw.method(Opcodes.ACC_PUBLIC, "step", "()I", 1);
            step.add(Insn.var(Opcodes.ALOAD, 0));
            step.add(Insn.field(Opcodes.GETFIELD, genName, F_STEP, "I"));
            step.add(Insn.op(Opcodes.IRETURN));

            MethodBuilder future = cw.method(Opcodes.ACC_PUBLIC, "future", "()L" + FUTURE + ";", 1);
            future.add(Insn.var(Opcodes.ALOAD, 0));
            future.add(Insn.field(Opcodes.GETFIELD, genName, F_FUTURE, "L" + FUTURE + ";"));
            future.add(Insn.op(Opcodes.ARETURN));

            MethodBuilder runner = cw.method(Opcodes.ACC_PUBLIC, "runner", "()L" + RUNNER + ";", 1);
            runner.add(Insn.var(Opcodes.ALOAD, 0));
            runner.add(Insn.field(Opcodes.GETFIELD, genName, F_RUNNER, "L" + RUNNER + ";"));
            runner.add(Insn.op(Opcodes.ARETURN));

            MethodBuilder init = cw.method(
                Opcodes.ACC_PUBLIC, "init", "(Ljava/lang/Object;L" + RUNNER + ";L" + FUTURE + ";)V", 4);
            init.add(Insn.var(Opcodes.ALOAD, 0));
            init.add(Insn.var(Opcodes.ALOAD, 1));
            init.add(Insn.type(Opcodes.CHECKCAST, declaringName));
            init.add(Insn.field(Opcodes.PUTFIELD, genName, F_SELF, "L" + declaringName + ";"));
            init.add(Insn.var(Opcodes.ALOAD, 0));
            init.add(Insn.ldc(Integer.valueOf(0)));
            init.add(Insn.field(Opcodes.PUTFIELD, genName, F_STEP, "I"));
            init.add(Insn.var(Opcodes.ALOAD, 0));
            init.add(Insn.var(Opcodes.ALOAD, 2));
            init.add(Insn.field(Opcodes.PUTFIELD, genName, F_RUNNER, "L" + RUNNER + ";"));
            init.add(Insn.var(Opcodes.ALOAD, 0));
            init.add(Insn.var(Opcodes.ALOAD, 3));
            init.add(Insn.field(Opcodes.PUTFIELD, genName, F_FUTURE, "L" + FUTURE + ";"));
            init.add(Insn.op(Opcodes.RETURN));
        }

        // -------------------------------------------------------------- emit

        private boolean isAwaitCall(Insn in)
        {
            if(in.opcode != Opcodes.INVOKESTATIC)
                return false;
            if(!"await".equals(in.name) && !"await0".equals(in.name))
                return false;
            String expected = "await".equals(in.name)
                ? "(L" + BASIC_AWAIT + ";)V"
                : "(L" + FUTURE + ";)V";
            if(!expected.equals(in.desc))
                return false;
            Class<?> owner = access.load(in.owner);
            return owner != null && AsyncFunction.class.isAssignableFrom(owner);
        }

        private void emitSelf(MethodBuilder run)
        {
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.field(Opcodes.GETFIELD, genName, F_SELF, "L" + declaringName + ";"));
        }

        private static char kindOf(int op)
        {
            switch(op)
            {
                case Opcodes.ILOAD:
                case Opcodes.ISTORE:
                case Opcodes.IINC:
                    return 'I';
                case Opcodes.LLOAD:
                case Opcodes.LSTORE:
                    return 'J';
                case Opcodes.FLOAD:
                case Opcodes.FSTORE:
                    return 'F';
                case Opcodes.DLOAD:
                case Opcodes.DSTORE:
                    return 'D';
                case Opcodes.ALOAD:
                case Opcodes.ASTORE:
                    return 'A';
                default:
                    throw new IllegalStateException("not a variable opcode: " + op);
            }
        }

        private static String kindDesc(char kind)
        {
            switch(kind)
            {
                case 'I':
                    return "I";
                case 'J':
                    return "J";
                case 'F':
                    return "F";
                case 'D':
                    return "D";
                default:
                    return "Ljava/lang/Object;";
            }
        }

        private int varField(int slot, char kind)
        {
            String key = slot + ":" + kind;
            Integer i = varFields.get(key);
            if(i == null)
            {
                i = Integer.valueOf(varFieldDescs.size());
                varFields.put(key, i);
                varFieldDescs.add(kindDesc(kind));
            }
            return i.intValue();
        }

        private void emitVar(MethodBuilder run, Insn in, Analyzer.Frame f)
        {
            int op = in.opcode;
            char kind = kindOf(op);
            String fieldName = "$sl$v" + varField(in.var, kind);
            String desc = kindDesc(kind);
            switch(op)
            {
                case Opcodes.ILOAD:
                case Opcodes.LLOAD:
                case Opcodes.FLOAD:
                case Opcodes.DLOAD:
                case Opcodes.ALOAD:
                {
                    if(kind == 'A')
                    {
                        Type t = f.local(in.var);
                        if(t.sort == Type.NULL)
                        {
                            // the verifier says this local is definitely null here
                            run.add(Insn.op(Opcodes.ACONST_NULL));
                            return;
                        }
                        if(t.sort == Type.UNINIT)
                            throw new StacklessException(
                                "template() keeps an uninitialized object in a local variable, which cannot be hoisted");
                        run.add(Insn.var(Opcodes.ALOAD, 0));
                        run.add(Insn.field(Opcodes.GETFIELD, genName, fieldName, desc));
                        if(!"java/lang/Object".equals(t.name))
                            run.add(Insn.type(Opcodes.CHECKCAST, t.name));
                    }
                    else
                    {
                        run.add(Insn.var(Opcodes.ALOAD, 0));
                        run.add(Insn.field(Opcodes.GETFIELD, genName, fieldName, desc));
                    }
                    return;
                }
                case Opcodes.ISTORE:
                case Opcodes.LSTORE:
                case Opcodes.FSTORE:
                case Opcodes.DSTORE:
                case Opcodes.ASTORE:
                {
                    if(kind == 'A' && f.peek().sort == Type.UNINIT)
                        throw new StacklessException(
                            "template() keeps an uninitialized object in a local variable, which cannot be hoisted");
                    run.add(Insn.var(Opcodes.ALOAD, 0));
                    if(kind == 'J' || kind == 'D')
                    {
                        // ..., value(2 slots) -> ..., this, value
                        run.add(Insn.op(Opcodes.DUP_X2));
                        run.add(Insn.op(Opcodes.POP));
                    }
                    else
                        run.add(Insn.op(Opcodes.SWAP));
                    run.add(Insn.field(Opcodes.PUTFIELD, genName, fieldName, desc));
                    return;
                }
                case Opcodes.IINC:
                {
                    run.add(Insn.var(Opcodes.ALOAD, 0));
                    run.add(Insn.field(Opcodes.GETFIELD, genName, fieldName, "I"));
                    run.add(Insn.ldc(Integer.valueOf(in.incr)));
                    run.add(Insn.op(Opcodes.IADD));
                    // ..., sum -> ..., this, sum
                    run.add(Insn.var(Opcodes.ALOAD, 0));
                    run.add(Insn.op(Opcodes.SWAP));
                    run.add(Insn.field(Opcodes.PUTFIELD, genName, fieldName, "I"));
                    return;
                }
                default:
                    throw new IllegalStateException("unhandled variable opcode " + op);
            }
        }

        private void emitComplete(MethodBuilder run, int op)
        {
            emitMonitorExit(run);
            switch(op)
            {
                case Opcodes.IRETURN:
                    run.add(Insn.method(
                        Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
                    break;
                case Opcodes.LRETURN:
                    run.add(Insn.method(
                        Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false));
                    break;
                case Opcodes.FRETURN:
                    run.add(Insn.method(
                        Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false));
                    break;
                case Opcodes.DRETURN:
                    run.add(Insn.method(
                        Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false));
                    break;
                default:
                    break;
            }
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.field(Opcodes.GETFIELD, genName, F_FUTURE, "L" + FUTURE + ";"));
            run.add(Insn.op(Opcodes.SWAP));
            run.add(Insn.method(Opcodes.INVOKEVIRTUAL, FUTURE, "complete", "(Ljava/lang/Object;)Z", false));
            run.add(Insn.op(Opcodes.POP));
            run.add(Insn.op(Opcodes.RETURN));
        }

        private void emitAwait(MethodBuilder run, Insn in, Analyzer.Frame f, Label resume)
        {
            if(f.sp < 1)
                throw new StacklessException(
                    "await needs its argument on the operand stack in " + declaringName + ".template()");

            // The operand stack cannot survive a return, so every value it holds at the await
            // site is spilled into a field and reloaded on resumption.
            int[] slots = new int[f.sp];
            for(int k = f.sp - 1; k >= 0; k--)
            {
                Type t = f.stack[k];
                if(t.sort == Type.UNINIT)
                    throw new StacklessException(
                        "template() keeps an uninitialized object on the operand stack across an await in "
                            + declaringName + ".template(), which cannot be hoisted");
                if(t.sort == Type.NULL)
                {
                    // the verifier knows this value is null: no field needed
                    run.add(Insn.op(Opcodes.POP));
                    slots[k] = -1;
                    continue;
                }
                String desc = stackDesc(t);
                int idx = stackField(k, desc);
                slots[k] = idx;
                run.add(Insn.var(Opcodes.ALOAD, 0));
                if(t.size() == 2)
                {
                    // ..., value(2 slots) -> ..., this, value
                    run.add(Insn.op(Opcodes.DUP_X2));
                    run.add(Insn.op(Opcodes.POP));
                }
                else
                    run.add(Insn.op(Opcodes.SWAP));
                run.add(Insn.field(Opcodes.PUTFIELD, genName, "$sl$s" + idx, desc));
            }
            emitStackLoad(run, f.stack[f.sp - 1], slots[f.sp - 1]);

            int step = ++stepCounter;
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.ldc(Integer.valueOf(step)));
            run.add(Insn.field(Opcodes.PUTFIELD, genName, F_STEP, "I"));
            if("await".equals(in.name))
            {
                // runner.schedule(this, await)
                run.add(Insn.var(Opcodes.ALOAD, 0));
                run.add(Insn.field(Opcodes.GETFIELD, genName, F_RUNNER, "L" + RUNNER + ";"));
                run.add(Insn.op(Opcodes.SWAP));
                run.add(Insn.var(Opcodes.ALOAD, 0));
                run.add(Insn.op(Opcodes.SWAP));
                run.add(Insn.method(
                    Opcodes.INVOKEINTERFACE, RUNNER, "schedule", "(Ljava/lang/Runnable;L" + BASIC_AWAIT + ";)V", true));
            }
            else
            {
                // future.whenComplete(this) - this is a BiConsumer<Object, Throwable>
                run.add(Insn.var(Opcodes.ALOAD, 0));
                run.add(Insn.method(
                    Opcodes.INVOKEVIRTUAL, FUTURE, "whenComplete",
                    "(Ljava/util/function/BiConsumer;)L" + FUTURE + ";", false));
                run.add(Insn.op(Opcodes.POP));
            }
            run.add(Insn.op(Opcodes.RETURN));
            run.add(resume);
            for(int k = 0; k < f.sp - 1; k++)
                emitStackLoad(run, f.stack[k], slots[k]);
        }

        private void emitStackLoad(MethodBuilder run, Type t, int idx)
        {
            if(idx < 0)
            {
                run.add(Insn.op(Opcodes.ACONST_NULL));
                return;
            }
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.field(Opcodes.GETFIELD, genName, "$sl$s" + idx, stackDesc(t)));
            if(t.sort == Type.REF && !"java/lang/Object".equals(t.name))
                run.add(Insn.type(Opcodes.CHECKCAST, t.name));
        }

        private static String stackDesc(Type t)
        {
            switch(t.sort)
            {
                case Type.INT:
                    return "I";
                case Type.FLOAT:
                    return "F";
                case Type.LONG:
                    return "J";
                case Type.DOUBLE:
                    return "D";
                default:
                    return "Ljava/lang/Object;";
            }
        }

        /**
         * The spill field of stack position {@code position}. Every position needs its own field:
         * two values of the same kind on the operand stack at an await would otherwise share one.
         */
        private int stackField(int position, String desc)
        {
            String key = position + ":" + desc;
            Integer i = stackFields.get(key);
            if(i == null)
            {
                i = Integer.valueOf(stackFieldDescs.size());
                stackFields.put(key, i);
                stackFieldDescs.add(desc);
            }
            return i.intValue();
        }

        /** Releases the monitor of a synchronized template(); a no-op otherwise. */
        private void emitMonitorExit(MethodBuilder run)
        {
            if(!syncMethod)
                return;
            run.add(Insn.var(Opcodes.ALOAD, 0));
            run.add(Insn.field(Opcodes.GETFIELD, genName, F_SELF, "L" + declaringName + ";"));
            run.add(Insn.op(Opcodes.MONITOREXIT));
        }

        private void emitMember(MethodBuilder run, Insn in)
        {
            int op = in.opcode;
            boolean isField = op == Opcodes.GETFIELD || op == Opcodes.PUTFIELD
                || op == Opcodes.GETSTATIC || op == Opcodes.PUTSTATIC;

            if(op == Opcodes.INVOKESPECIAL && !"<init>".equals(in.name))
            {
                // Either a private method call or a super call. The state machine is not a subclass
                // of the coroutine class, so a super call is only expressible through a bridge - but
                // when nothing between the coroutine class and the target overrides the method, a
                // plain virtual call reaches exactly the same implementation.
                Consts.CRef ref = new Consts.CRef(in.owner, in.name, in.desc, in.itf);
                boolean isPrivate = access.isPrivate(in.owner, in.name, in.desc, false);
                if(!isPrivate && !isOverridden(in.owner, in.name, in.desc))
                {
                    if(access.canAccess(in.owner, in.name, in.desc, false))
                    {
                        run.add(Insn.method(
                            in.itf ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL,
                            in.owner, in.name, in.desc, in.itf));
                        return;
                    }
                    MethodBuilder b = bridgeMethod(ref, false);
                    run.add(Insn.method(Opcodes.INVOKESTATIC, genName, b.name, b.desc, false));
                    return;
                }
                MethodBuilder b = isPrivate ? bridgeMethod(ref, false) : bridgeSpecial(ref);
                run.add(Insn.method(Opcodes.INVOKESTATIC, genName, b.name, b.desc, false));
                return;
            }

            boolean isWrite = op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC;
            if(isWrite
                ? access.canWrite(in.owner, in.name, in.desc)
                : access.canAccess(in.owner, in.name, in.desc, isField))
            {
                run.add(in);
                return;
            }

            boolean isStatic = op == Opcodes.INVOKESTATIC || op == Opcodes.GETSTATIC || op == Opcodes.PUTSTATIC;
            MethodBuilder b;
            if(isField)
                b = bridgeField(
                    new Consts.CRef(in.owner, in.name, in.desc, false), isStatic,
                    op == Opcodes.GETFIELD || op == Opcodes.GETSTATIC, "Ljava/lang/Object;");
            else
                b = bridgeMethod(new Consts.CRef(in.owner, in.name, in.desc, in.itf), isStatic);
            run.add(Insn.method(Opcodes.INVOKESTATIC, genName, b.name, b.desc, false));
        }

        private void emitIndy(MethodBuilder run, Insn in)
        {
            if(in.bsm == null)
                throw new StacklessException("invokedynamic without a bootstrap method in template()");
            run.add(Insn.indy(in.name, in.desc, rewriteBootstrap(in.bsm)));
        }

        private Consts.CDynamic rewriteDynamic(Consts.CDynamic d)
        {
            if(d.bsm == null)
                throw new StacklessException("constant dynamic without a bootstrap method in template()");
            Consts.CBootstrap bsm = rewriteBootstrap(d.bsm);
            return bsm == d.bsm ? d : new Consts.CDynamic(d.name, d.desc, bsm);
        }

        /** Rewrites every member reference of a bootstrap method the machine cannot reach. */
        private Consts.CBootstrap rewriteBootstrap(Consts.CBootstrap bsm)
        {
            Object[] args = bsm.args.clone();
            boolean changed = false;
            for(int i = 0; i < args.length; i++)
            {
                if(args[i] instanceof Consts.CHandle)
                {
                    Consts.CHandle h = (Consts.CHandle) args[i];
                    Consts.CHandle rewritten = rewriteHandle(h);
                    if(rewritten != h)
                    {
                        args[i] = rewritten;
                        changed = true;
                    }
                }
                else if(args[i] instanceof Consts.CDynamic)
                {
                    Consts.CDynamic d = (Consts.CDynamic) args[i];
                    Consts.CDynamic rewritten = rewriteDynamic(d);
                    if(rewritten != d)
                    {
                        args[i] = rewritten;
                        changed = true;
                    }
                }
            }
            Consts.CHandle bsmHandle = rewriteHandle(bsm.bsm);
            if(bsmHandle != bsm.bsm)
                changed = true;
            return changed ? new Consts.CBootstrap(bsmHandle, args) : bsm;
        }

        private Consts.CHandle rewriteHandle(Consts.CHandle h)
        {
            boolean field = h.kind == Opcodes.H_GETFIELD || h.kind == Opcodes.H_PUTFIELD
                || h.kind == Opcodes.H_GETSTATIC || h.kind == Opcodes.H_PUTSTATIC;
            boolean isStatic = h.kind == Opcodes.H_INVOKESTATIC || h.kind == Opcodes.H_GETSTATIC
                || h.kind == Opcodes.H_PUTSTATIC;
            if(h.kind == Opcodes.H_NEWINVOKESPECIAL)
            {
                if(access.canAccess(h.ref.owner, "<init>", h.ref.desc, false))
                    return h;
                return handleTo(bridgeConstructor(h.ref));
            }
            if(field)
            {
                boolean isRead = h.kind == Opcodes.H_GETFIELD || h.kind == Opcodes.H_GETSTATIC;
                boolean direct = isRead
                    ? access.canAccess(h.ref.owner, h.ref.name, h.ref.desc, true)
                    : access.canWrite(h.ref.owner, h.ref.name, h.ref.desc);
                if(direct)
                    return h;
                return handleTo(bridgeField(h.ref, isStatic, isRead, "L" + h.ref.owner + ";"));
            }
            if(h.kind == Opcodes.H_INVOKESPECIAL)
            {
                // a reference to a private method, or to a super method: the machine is not a
                // subclass of the owner, so it can never be resolved as invokespecial from here
                boolean isPrivate = access.isPrivate(h.ref.owner, h.ref.name, h.ref.desc, false);
                boolean overridden = !isPrivate && isOverridden(h.ref.owner, h.ref.name, h.ref.desc);
                return handleTo(overridden ? bridgeSpecial(h.ref) : bridgeMethod(h.ref, false));
            }
            if(access.canAccess(h.ref.owner, h.ref.name, h.ref.desc, false))
                return h;
            return handleTo(bridgeMethod(h.ref, isStatic));
        }

        // -------------------------------------------------------------- bridges

        /**
         * Every bridge calls a cached {@link java.lang.invoke.MethodHandle} with
         * {@code invokeExact}, so a member the generated class cannot reach directly costs one
         * direct handle invocation instead of a reflective call with boxing.
         */
        private String handleField()
        {
            String name = "$sl$h" + (handleCount++);
            cw.field(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, name,
                "Ljava/lang/invoke/MethodHandle;");
            return name;
        }

        private MethodBuilder clinit()
        {
            if(clinit == null)
                clinit = cw.method(Opcodes.ACC_STATIC, "<clinit>", "()V", 0);
            return clinit;
        }

        private String initHandle(String supportName, String supportDesc, Insn... args)
        {
            String handle = handleField();
            MethodBuilder c = clinit();
            for(Insn in : args)
                c.add(in);
            c.add(Insn.method(Opcodes.INVOKESTATIC, SUPPORT, supportName, supportDesc, false));
            c.add(Insn.field(Opcodes.PUTSTATIC, genName, handle, "Ljava/lang/invoke/MethodHandle;"));
            return handle;
        }

        private static String bridgeDesc(Consts.CRef ref, boolean isStatic, String[] params)
        {
            StringBuilder sb = new StringBuilder("(");
            if(!isStatic)
                sb.append('L').append(ref.owner).append(';');
            for(String p : params)
                sb.append(p);
            return sb.append(')').append(returnDesc(ref.desc)).toString();
        }

        private MethodBuilder invokeBridge(String name, String desc, String handle, String[] params, boolean receiver)
        {
            int slots = receiver ? 1 : 0;
            for(String p : params)
                slots += sizeOfDesc(p);
            MethodBuilder b = cw.method(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, name, desc, slots);
            b.add(Insn.field(Opcodes.GETSTATIC, genName, handle, "Ljava/lang/invoke/MethodHandle;"));
            int slot = 0;
            if(receiver)
            {
                b.add(Insn.var(Opcodes.ALOAD, 0));
                slot = 1;
            }
            for(String p : params)
            {
                b.add(Insn.var(loadOpcode(p), slot));
                slot += sizeOfDesc(p);
            }
            b.add(Insn.method(
                Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact", desc, false));
            b.add(Insn.op(returnOpcode(returnDesc(desc))));
            return b;
        }

        private MethodBuilder bridgeMethod(Consts.CRef ref, boolean isStatic)
        {
            String[] params = paramDescs(ref.desc);
            String desc = bridgeDesc(ref, isStatic, params);
            String handle = initHandle(
                "methodHandle",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/MethodHandle;",
                Insn.ldc(new Consts.CClass(ref.owner)),
                Insn.ldc(ref.name),
                Insn.ldc(ref.desc),
                Insn.ldc(new Consts.CMethodType(desc)));
            return invokeBridge("$sl$m" + (bridgeCount++), desc, handle, params, !isStatic);
        }

        /** A real {@code super.m()} call, through {@code MethodHandles.Lookup.findSpecial}. */
        private MethodBuilder bridgeSpecial(Consts.CRef ref)
        {
            String[] params = paramDescs(ref.desc);
            String desc = bridgeDesc(ref, false, params);
            String handle = initHandle(
                "specialHandle",
                "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/MethodHandle;",
                Insn.ldc(new Consts.CClass(ref.owner)),
                Insn.ldc(new Consts.CClass(declaringName)),
                Insn.ldc(ref.name),
                Insn.ldc(ref.desc),
                Insn.ldc(new Consts.CMethodType(desc)));
            return invokeBridge("$sl$m" + (bridgeCount++), desc, handle, params, true);
        }

        private MethodBuilder bridgeConstructor(Consts.CRef ref)
        {
            String[] params = paramDescs(ref.desc);
            StringBuilder sb = new StringBuilder("(");
            for(String p : params)
                sb.append(p);
            sb.append(")L").append(ref.owner).append(';');
            String desc = sb.toString();
            String handle = initHandle(
                "constructorHandle",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/MethodHandle;",
                Insn.ldc(new Consts.CClass(ref.owner)),
                Insn.ldc(ref.desc),
                Insn.ldc(new Consts.CMethodType(desc)));
            return invokeBridge("$sl$c" + (bridgeCount++), desc, handle, params, false);
        }

        private MethodBuilder bridgeField(Consts.CRef ref, boolean isStatic, boolean isRead, String receiverDesc)
        {
            StringBuilder sb = new StringBuilder("(");
            if(!isStatic)
                sb.append(receiverDesc);
            if(!isRead)
                sb.append(ref.desc);
            sb.append(')').append(isRead ? ref.desc : "V");
            String desc = sb.toString();

            String handle = initHandle(
                "fieldHandle",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;ILjava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/MethodHandle;",
                Insn.ldc(new Consts.CClass(ref.owner)),
                Insn.ldc(ref.name),
                Insn.ldc(ref.desc),
                Insn.ldc(Integer.valueOf(isRead ? 1 : 0)),
                Insn.ldc(new Consts.CMethodType(desc)));

            int slots = (isStatic ? 0 : 1) + (isRead ? 0 : sizeOfDesc(ref.desc));
            String name = "$sl$f" + (bridgeCount++);
            MethodBuilder b = cw.method(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, name, desc, slots);
            b.add(Insn.field(Opcodes.GETSTATIC, genName, handle, "Ljava/lang/invoke/MethodHandle;"));
            int slot = 0;
            if(!isStatic)
            {
                b.add(Insn.var(Opcodes.ALOAD, 0));
                slot = 1;
            }
            if(!isRead)
                b.add(Insn.var(loadOpcode(ref.desc), slot));
            b.add(Insn.method(
                Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact", desc, false));
            b.add(Insn.op(returnOpcode(isRead ? ref.desc : "V")));
            return b;
        }

        /**
         * True when something between the coroutine class and {@code owner} overrides the
         * method, in which case a virtual call would not reach the super implementation.
         */
        private boolean isOverridden(String owner, String name, String desc)
        {
            Class<?> ownerClass = access.load(owner);
            if(ownerClass == null)
                return true;
            Class<?>[] params;
            try
            {
                params = StacklessSupport.paramClasses(ownerClass, desc);
            }
            catch(Throwable e)
            {
                return true;
            }

            if(ownerClass.isInterface())
            {
                for(Class<?> c = user; c != null; c = c.getSuperclass())
                {
                    if(declaresVirtual(c, name, params))
                        return true;
                    for(Class<?> itf : interfacesOf(c))
                        if(itf != ownerClass && declaresVirtual(itf, name, params))
                            return true;
                }
                return false;
            }

            boolean reached = false;
            for(Class<?> c = user; c != null; c = c.getSuperclass())
            {
                if(c == ownerClass)
                {
                    reached = true;
                    break;
                }
                if(declaresVirtual(c, name, params))
                    return true;
            }
            return !reached;
        }

        private static boolean declaresVirtual(Class<?> c, String name, Class<?>[] params)
        {
            try
            {
                Method m = c.getDeclaredMethod(name, params);
                int mods = m.getModifiers();
                return !Modifier.isPrivate(mods) && !Modifier.isStatic(mods);
            }
            catch(NoSuchMethodException e)
            {
                return false;
            }
        }

        private static List<Class<?>> interfacesOf(Class<?> c)
        {
            List<Class<?>> out = new ArrayList<Class<?>>();
            collectInterfaces(c, out);
            return out;
        }

        private static void collectInterfaces(Class<?> c, List<Class<?>> out)
        {
            for(Class<?> itf : c.getInterfaces())
                if(!out.contains(itf))
                {
                    out.add(itf);
                    collectInterfaces(itf, out);
                }
        }

        private Consts.CHandle handleTo(MethodBuilder b)
        {
            return new Consts.CHandle(
                Opcodes.H_INVOKESTATIC, new Consts.CRef(genName, b.name, b.desc, false));
        }

        private static String[] paramDescs(String methodDesc)
        {
            List<String> out = new ArrayList<String>();
            int[] pos = {1};
            while(methodDesc.charAt(pos[0]) != ')')
            {
                int start = pos[0];
                Type.parse(methodDesc, pos);
                out.add(methodDesc.substring(start, pos[0]));
            }
            return out.toArray(new String[0]);
        }

        private static String returnDesc(String methodDesc)
        {
            return methodDesc.substring(methodDesc.indexOf(')') + 1);
        }

        private static int sizeOfDesc(String desc)
        {
            return "J".equals(desc) || "D".equals(desc) ? 2 : 1;
        }

        private static int loadOpcode(String desc)
        {
            switch(desc.charAt(0))
            {
                case 'Z':
                case 'B':
                case 'C':
                case 'S':
                case 'I':
                    return Opcodes.ILOAD;
                case 'J':
                    return Opcodes.LLOAD;
                case 'F':
                    return Opcodes.FLOAD;
                case 'D':
                    return Opcodes.DLOAD;
                default:
                    return Opcodes.ALOAD;
            }
        }

        private static int returnOpcode(String desc)
        {
            switch(desc.charAt(0))
            {
                case 'V':
                    return Opcodes.RETURN;
                case 'Z':
                case 'B':
                case 'C':
                case 'S':
                case 'I':
                    return Opcodes.IRETURN;
                case 'J':
                    return Opcodes.LRETURN;
                case 'F':
                    return Opcodes.FRETURN;
                case 'D':
                    return Opcodes.DRETURN;
                default:
                    return Opcodes.ARETURN;
            }
        }

    }

    // ------------------------------------------------------------------ accessibility

    /** Decides whether the generated class can reach a member without a bridge. */
    private static final class Access
    {
        private final Class<?> user;
        private final ClassLoader loader;
        private final boolean sameLoader;

        Access(Class<?> user, ClassLoader loader, boolean sameLoader)
        {
            this.user = user;
            this.loader = loader;
            this.sameLoader = sameLoader;
        }

        Class<?> load(String internalName)
        {
            try
            {
                return Class.forName(internalName.replace('/', '.'), false, loader);
            }
            catch(Throwable e)
            {
                return null;
            }
        }

        private int modifiers(String owner, String name, String desc, boolean field)
        {
            Class<?> c = load(owner);
            if(c == null)
                return -1;
            if(!field && "<init>".equals(name))
            {
                try
                {
                    Class<?>[] params = StacklessSupport.paramClasses(c, desc);
                    for(Class<?> k = c; k != null; k = k.getSuperclass())
                        try
                        {
                            return k.getDeclaredConstructor(params).getModifiers();
                        }
                        catch(NoSuchMethodException ignored)
                        {
                        }
                }
                catch(Throwable e)
                {
                    return -1;
                }
                return -1;
            }
            if(field)
            {
                for(Class<?> k = c; k != null; k = k.getSuperclass())
                {
                    try
                    {
                        return k.getDeclaredField(name).getModifiers();
                    }
                    catch(NoSuchFieldException ignored)
                    {
                    }
                    for(Class<?> itf : k.getInterfaces())
                    {
                        try
                        {
                            return itf.getDeclaredField(name).getModifiers();
                        }
                        catch(NoSuchFieldException ignored)
                        {
                        }
                    }
                }
                return -1;
            }
            Class<?>[] params;
            try
            {
                params = StacklessSupport.paramClasses(c, desc);
            }
            catch(Throwable e)
            {
                return -1;
            }
            for(Class<?> k = c; k != null; k = k.getSuperclass())
            {
                try
                {
                    return k.getDeclaredMethod(name, params).getModifiers();
                }
                catch(NoSuchMethodException ignored)
                {
                }
                for(Class<?> itf : k.getInterfaces())
                {
                    try
                    {
                        return itf.getDeclaredMethod(name, params).getModifiers();
                    }
                    catch(NoSuchMethodException ignored)
                    {
                    }
                }
            }
            return -1;
        }

        boolean canAccess(String owner, String name, String desc, boolean field)
        {
            int mods = modifiers(owner, name, desc, field);
            if(mods < 0)
                return true; // unknown member: assume the best
            if(Modifier.isPublic(mods))
                return true;
            if(Modifier.isPrivate(mods))
                return false;
            Class<?> c = load(owner);
            // protected and package private need the same runtime package; a protected member
            // from another package would additionally need the receiver to be the generated class
            return sameRuntimePackage(c, user);
        }

        boolean isPrivate(String owner, String name, String desc, boolean field)
        {
            int mods = modifiers(owner, name, desc, field);
            return mods >= 0 && Modifier.isPrivate(mods);
        }

        boolean isFinal(String owner, String name, String desc, boolean field)
        {
            int mods = modifiers(owner, name, desc, field);
            return mods >= 0 && Modifier.isFinal(mods);
        }

        /**
         * True when the machine may write the field with a plain {@code putfield} /
         * {@code putstatic}. The JVM refuses a write to a final field from any class but the
         * declaring one, so a final field - however public - always goes through a bridge, and
         * so does a field whose modifiers cannot be determined.
         */
        boolean canWrite(String owner, String name, String desc)
        {
            int mods = modifiers(owner, name, desc, true);
            if(mods < 0 || Modifier.isFinal(mods))
                return false;
            return canAccess(owner, name, desc, true);
        }

        private boolean sameRuntimePackage(Class<?> a, Class<?> b)
        {
            if(a == null || b == null)
                return false;
            if(!packageOf(a).equals(packageOf(b)))
                return false;
            return sameLoader || a.getClassLoader() == b.getClassLoader();
        }

        private static String packageOf(Class<?> c)
        {
            String n = c.getName();
            int i = n.lastIndexOf('.');
            return i < 0 ? "" : n.substring(0, i);
        }
    }
}
