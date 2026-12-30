package io.github.gmcnicol.taxi;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/** Reaching definitions for javac bytecode. No class loading, evaluation of constants or execution of bootstrap code. */
final class BytecodeFlow {
    // Each slot contains the instructions which may have produced it. Longs and doubles occupy two slots.
    private static final class Frame {
        final List<Set<AbstractInsnNode>> slots = new ArrayList<>();

        Frame copy(int size) {
            var copy = new Frame();
            copy.slots.addAll(slots.subList(0, size));
            return copy;
        }

        void push(Set<AbstractInsnNode> value, int width) {
            for (int i = 0; i < width; i++) slots.add(value);
        }

        Set<AbstractInsnNode> pop(int width) {
            for (int i = 1; i < width; i++) slots.removeLast();
            return slots.removeLast();
        }
    }

    final Map<AbstractInsnNode, Integer> parameters = new HashMap<>();
    final Map<AbstractInsnNode, List<Set<AbstractInsnNode>>> operands = new HashMap<>();
    final Map<AbstractInsnNode, Set<AbstractInsnNode>> extra = new HashMap<>();
    final Set<AbstractInsnNode> returns = new LinkedHashSet<>();
    private final Map<AbstractInsnNode, Frame> before = new HashMap<>();
    private final ArrayDeque<AbstractInsnNode> pending = new ArrayDeque<>();
    private final Set<AbstractInsnNode> retried = new HashSet<>();

    BytecodeFlow(MethodNode method) {
        if (method.instructions.size() == 0) return;
        var handlers = new HashMap<AbstractInsnNode, List<AbstractInsnNode>>();
        for (var block : method.tryCatchBlocks) {
            for (var node = block.start.getNext(); node != block.end; node = node.getNext()) {
                if (node.getOpcode() == ATHROW) handlers.computeIfAbsent(node, ignored -> new ArrayList<>()).add(block.handler);
            }
        }
        controls(method.instructions, handlers);
        Frame start = new Frame();
        if ((method.access & ACC_STATIC) == 0) parameter(start, 1);
        for (Type type : Type.getArgumentTypes(method.desc)) parameter(start, type.getSize());
        start.push(Set.of(), method.maxLocals - start.slots.size());
        merge(method.instructions.getFirst(), start);
        while (!pending.isEmpty()) {
            var node = pending.remove();
            var frame = before.get(node);
            for (var block : method.tryCatchBlocks) {
                int index = method.instructions.indexOf(node);
                if (index >= method.instructions.indexOf(block.start) && index < method.instructions.indexOf(block.end)) {
                    if (node.getOpcode() == ATHROW) {
                        operands.put(block.handler, List.of());
                        depend(block.handler, Set.of(node));
                    }
                    Frame handler = frame.copy(method.maxLocals);
                    handler.push(Set.of(block.handler), 1);
                    merge(block.handler, handler);
                }
            }
            Frame after = frame.copy(frame.slots.size());
            execute(node, after);
            for (var next : successors(node)) merge(next, after);
        }
        for (var node : method.instructions) {
            if (!operands.containsKey(node)) continue;
            // Keep aliases exact for other analyses. A conditional load/store may select two existing
            // values (not just constants), so carry its decision to the consumer, not to both producers.
            var inputs = operands.get(node);
            for (int i = 0; i < inputs.size(); i++) {
                var input = inputs.get(i);
                if (input.stream().noneMatch(BytecodeFlow::branch)) continue;
                var producers = new LinkedHashSet<>(input);
                for (var value : input) if (branch(value)) {
                    depend(node, Set.of(value));
                    producers.remove(value);
                }
                inputs.set(i, producers);
            }
            if (node.getOpcode() >= IRETURN && node.getOpcode() <= ARETURN) returns.add(node);
            if (arrayStore(node)) {
                for (var array : inputs.getFirst()) depend(array, inputs.getLast());
            }
        }
        // Catch-only effects can reveal a callee's inputs, and a catch can retry a fenced transfer.
        for (var block : method.tryCatchBlocks) {
            var handler = reachable(block.handler);
            var exceptional = new HashSet<>(handler);
            exceptional.removeAll(reachable(block.end));
            var arguments = new HashSet<AbstractInsnNode>();
            for (var node = block.start.getNext(); node != block.end; node = node.getNext()) {
                if (!(node instanceof MethodInsnNode)) continue;
                if (handler.contains(node)) retried.add(node);
                for (var input : operands.getOrDefault(node, List.of())) arguments.addAll(input);
            }
            for (var effect : exceptional) depend(effect, arguments);
        }
        before.clear();
    }

    static boolean arrayStore(AbstractInsnNode node) {
        return node.getOpcode() >= IASTORE && node.getOpcode() <= SASTORE;
    }

    private void parameter(Frame start, int width) {
        var value = new VarInsnNode(ALOAD, start.slots.size());
        parameters.put(value, parameters.size());
        start.push(Set.of(value), width);
    }

    void depend(AbstractInsnNode node, Set<AbstractInsnNode> values) {
        extra.computeIfAbsent(node, ignored -> new HashSet<>()).addAll(values);
    }

    private static boolean branch(AbstractInsnNode node) {
        return node instanceof JumpInsnNode && node.getOpcode() != GOTO
                || node instanceof TableSwitchInsnNode || node instanceof LookupSwitchInsnNode;
    }

    private Set<AbstractInsnNode> selected(AbstractInsnNode node, Set<AbstractInsnNode> values) {
        if (!extra.containsKey(node)) return values;
        var selected = new LinkedHashSet<>(values);
        for (var condition : extra.get(node)) if (branch(condition)) selected.add(condition);
        return selected;
    }

    // A decision controls the instructions guaranteed on one successor but not on every path to
    // exit (postdominators). Unlike reachability alone, this handles loop bodies and their joins.
    private void controls(InsnList code, Map<AbstractInsnNode, List<AbstractInsnNode>> handlers) {
        var branches = new ArrayList<AbstractInsnNode>();
        for (var node : code) if (branch(node)) branches.add(node);
        if (branches.isEmpty()) return;
        var post = new BitSet[code.size()];
        boolean changed;
        do {
            changed = false;
            for (int i = code.size() - 1; i >= 0; i--) {
                var node = code.get(i);
                var next = node.getOpcode() == ATHROW ? handlers.getOrDefault(node, List.of()) : successors(node);
                BitSet common = next.isEmpty() ? new BitSet() : null;
                for (var successor : next) {
                    var path = post[code.indexOf(successor)];
                    if (path == null) continue;
                    if (common == null) common = (BitSet) path.clone();
                    else common.and(path);
                }
                if (common == null) continue;
                common.set(i);
                if (!common.equals(post[i])) {
                    post[i] = common;
                    changed = true;
                }
            }
        } while (changed);
        for (var branch : branches) {
            var controlled = new BitSet();
            for (var next : successors(branch)) {
                var path = post[code.indexOf(next)];
                if (path == null) {
                    // An arm without a normal exit has no join.
                    for (var dependent : reachable(next)) depend(dependent, Set.of(branch));
                } else controlled.or(path);
            }
            var common = post[code.indexOf(branch)];
            if (common != null) controlled.andNot(common);
            controlled.stream().forEach(i -> depend(code.get(i), Set.of(branch)));
        }
    }

    boolean repeated(AbstractInsnNode node) {
        return retried.contains(node) || successors(node).stream().anyMatch(next -> reachable(next).contains(node));
    }

    private static Set<AbstractInsnNode> reachable(AbstractInsnNode start) {
        var seen = new HashSet<AbstractInsnNode>();
        var queue = new ArrayDeque<>(List.of(start));
        while (!queue.isEmpty()) {
            var node = queue.remove();
            if (seen.add(node)) queue.addAll(successors(node));
        }
        return seen;
    }

    private static List<AbstractInsnNode> successors(AbstractInsnNode node) {
        int op = node.getOpcode();
        if (node instanceof JumpInsnNode jump) {
            return op == GOTO ? List.of(jump.label) : List.of(jump.label, node.getNext());
        }
        if (node instanceof TableSwitchInsnNode table) return targets(table.dflt, table.labels);
        if (node instanceof LookupSwitchInsnNode lookup) return targets(lookup.dflt, lookup.labels);
        if (op == ATHROW || op >= IRETURN && op <= RETURN || node.getNext() == null) return List.of();
        return List.of(node.getNext());
    }

    private static List<AbstractInsnNode> targets(LabelNode fallback, List<LabelNode> labels) {
        List<AbstractInsnNode> result = new ArrayList<>(labels);
        result.add(fallback);
        return result;
    }

    private void merge(AbstractInsnNode next, Frame incoming) {
        var frame = before.get(next);
        if (frame == null) {
            before.put(next, incoming.copy(incoming.slots.size()));
            pending.add(next);
            return;
        }
        if (frame.slots.size() != incoming.slots.size()) throw new IllegalArgumentException("inconsistent stack");
        boolean changed = false;
        for (int i = 0; i < frame.slots.size(); i++) {
            var existing = frame.slots.get(i);
            var addition = incoming.slots.get(i);
            if (!existing.containsAll(addition)) {
                var joined = new LinkedHashSet<>(existing);
                joined.addAll(addition);
                frame.slots.set(i, joined);
                changed = true;
            }
        }
        if (changed) pending.add(next);
    }

    private void execute(AbstractInsnNode node, Frame f) {
        int op = node.getOpcode();
        if (op < 0) return;
        var inputs = new ArrayList<Set<AbstractInsnNode>>();
        operands.put(node, inputs);
        int consume = 0;
        int produce = 0;
        switch (op) {
            case NOP, GOTO, RETURN -> { }
            case ACONST_NULL, ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5,
                    FCONST_0, FCONST_1, FCONST_2, BIPUSH, SIPUSH, NEW -> produce = 1;
            case LCONST_0, LCONST_1, DCONST_0, DCONST_1 -> produce = 2;
            case LDC -> {
                Object c = ((LdcInsnNode) node).cst;
                produce = c instanceof Long || c instanceof Double ? 2 : 1;
            }
            case ILOAD, FLOAD, ALOAD, LLOAD, DLOAD -> {
                var values = f.slots.get(((VarInsnNode) node).var);
                f.push(selected(node, values), op == LLOAD || op == DLOAD ? 2 : 1);
            }
            case ISTORE, FSTORE, ASTORE, LSTORE, DSTORE -> {
                var value = f.pop(op == LSTORE || op == DSTORE ? 2 : 1);
                inputs.add(value);
                f.slots.set(((VarInsnNode) node).var, selected(node, value));
            }
            case IINC -> {
                int slot = ((IincInsnNode) node).var;
                inputs.add(f.slots.set(slot, Set.of(node)));
            }
            case DUP, DUP_X1, DUP_X2, DUP2, DUP2_X1, DUP2_X2 -> {
                int width = op >= DUP2 ? 2 : 1;
                int top = f.slots.size() - width;
                f.slots.addAll(top - (op - DUP) % 3, new ArrayList<>(f.slots.subList(top, top + width)));
            }
            case SWAP -> java.util.Collections.swap(f.slots, f.slots.size() - 1, f.slots.size() - 2);
            case IASTORE, LASTORE, FASTORE, DASTORE, AASTORE, BASTORE, CASTORE, SASTORE -> {
                inputs.add(f.pop(op == LASTORE || op == DASTORE ? 2 : 1));
                inputs.addFirst(f.pop(1));
                inputs.addFirst(f.pop(1));
            }
            case GETSTATIC, GETFIELD, PUTFIELD, PUTSTATIC -> {
                int width = Type.getType(((FieldInsnNode) node).desc).getSize();
                if (op == GETFIELD || op == GETSTATIC) produce = width;
                else inputs.add(f.pop(width));
                if (op == GETFIELD || op == PUTFIELD) inputs.addFirst(f.pop(1));
            }
            case INVOKEVIRTUAL, INVOKEINTERFACE, INVOKESPECIAL, INVOKESTATIC, INVOKEDYNAMIC -> {
                String desc = node instanceof MethodInsnNode call ? call.desc : ((InvokeDynamicInsnNode) node).desc;
                for (var arg : List.of(Type.getArgumentTypes(desc)).reversed()) inputs.addFirst(f.pop(arg.getSize()));
                if (op != INVOKESTATIC && op != INVOKEDYNAMIC) inputs.addFirst(f.pop(1));
                produce = Type.getReturnType(desc).getSize();
            }
            case IRETURN, FRETURN, ARETURN, ATHROW, POP, MONITORENTER, MONITOREXIT, IFNULL, IFNONNULL,
                    IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, TABLESWITCH, LOOKUPSWITCH -> consume = 1;
            case LRETURN, DRETURN, POP2, IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE,
                    IF_ACMPEQ, IF_ACMPNE -> consume = 2;
            case INEG, FNEG, I2F, F2I, I2B, I2C, I2S, ARRAYLENGTH, NEWARRAY, ANEWARRAY, INSTANCEOF -> consume = produce = 1;
            case CHECKCAST -> inputs.add(f.slots.getLast()); // preserve identity, including aliases of the receiver
            case MULTIANEWARRAY -> { consume = ((MultiANewArrayInsnNode) node).dims; produce = 1; }
            case I2L, I2D, F2L, F2D -> { consume = 1; produce = 2; }
            case L2D, D2L, LNEG, DNEG, LALOAD, DALOAD -> consume = produce = 2;
            case IALOAD, FALOAD, AALOAD, BALOAD, CALOAD, SALOAD, FCMPL, FCMPG, L2I, L2F, D2I, D2F,
                    IADD, ISUB, IMUL, IDIV, IREM, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
                    FADD, FSUB, FMUL, FDIV, FREM -> { consume = 2; produce = 1; }
            case LSHL, LSHR, LUSHR -> { consume = 3; produce = 2; }
            case LCMP, DCMPL, DCMPG -> { consume = 4; produce = 1; }
            case LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR, DADD, DSUB, DMUL, DDIV, DREM -> {
                consume = 4; produce = 2;
            }
            default -> throw new IllegalArgumentException("unsupported opcode");
        }
        for (int i = 0; i < consume; i++) inputs.addFirst(f.pop(1));
        f.push(Set.of(node), produce);
    }
}
