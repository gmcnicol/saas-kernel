package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.*;
import org.apache.maven.plugin.MojoFailureException;
import org.objectweb.asm.tree.*;

/** Call-site proofs on the reviewed JOSE graph, never a permission for an interface. */
final class DecoderBindings {
    private static final String OAUTH = SPRING + "security/oauth2/";
    private static final String JWT = OAUTH + "jwt/Jwt";
    private static final String API = JWT + "Decoder";
    static final String DECODER = OAUTH + "jwt/NimbusJwtDecoder";
    static final String BUILDER = DECODER + "$JwkSetUriJwtDecoderBuilder";
    static final String VALIDATOR = OAUTH + "core/OAuth2TokenValidator";
    private static final String COMPOSITE = OAUTH + "core/DelegatingOAuth2TokenValidator";
    private static final String RESULT = VALIDATOR + "Result";
    private static final String FIELD = "L" + API + ";";

    private final OperationInventory inventory;
    final Set<AbstractInsnNode> bound = new HashSet<>();
    private final Set<MethodInsnNode> injected = new HashSet<>();

    DecoderBindings(OperationInventory inventory) { this.inventory = inventory; }

    // Collect the complete expression before traversal reaches the validator allocations.
    void collect() {
        for (var type : inventory.classes.values()) {
            for (var method : type.methods) {
                for (var node : method.instructions) {
                    if (!(node instanceof MethodInsnNode call) || !(call.owner.equals(DECODER) || call.owner.equals(API))) continue;
                    boolean decode = matches(call, INVOKEVIRTUAL, DECODER, "decode", "(Ljava/lang/String;)L" + JWT + ";")
                            || matches(call, INVOKEINTERFACE, API, "decode", "(Ljava/lang/String;)L" + JWT + ";");
                    boolean setup = matches(call, INVOKEVIRTUAL, DECODER, "setJwtValidator", "(L" + VALIDATOR + ";)V");
                    if (!decode && !setup) continue;
                    var caller = new Method(type.name, method.name, method.desc);
                    var flow = inventory.flow(caller, method);
                    if (flow == null) return;
                    var inputs = flow.operands.get(call);
                    if (inputs == null) continue;
                    var receiver = one(inputs.getFirst());
                    if (decode && receiver instanceof FieldInsnNode) injected.add(call);
                    else if (!fresh(receiver) || setup && !validator(flow, one(inputs.getLast()))) {
                        inventory.violations.add("SK006: " + caller.display() + " unbound JWT decoder or validator; use a fresh stock decoder and inspected validators");
                        return;
                    }
                    bound.add(call);
                }
            }
        }
    }

    // DependencyBoundary independently rejects every build not paired with the exact String factory.
    private static boolean fresh(AbstractInsnNode node) {
        return matches(node, INVOKEVIRTUAL, BUILDER, "build", "()L" + DECODER + ";");
    }

    private boolean issuer(AbstractInsnNode node) {
        if (!matches(node, INVOKESTATIC, JWT + "Validators", "createDefaultWithIssuer", "(Ljava/lang/String;)L" + VALIDATOR + ";")) return false;
        bound.add(node);
        return true;
    }

    private boolean validator(BytecodeFlow flow, AbstractInsnNode node) {
        if (issuer(node)) return true;
        if (!(node instanceof TypeInsnNode allocation) || node.getOpcode() != NEW || !allocation.desc.equals(COMPOSITE)) return false;
        for (var entry : flow.operands.entrySet()) {
            if (!matches(entry.getKey(), INVOKESPECIAL, COMPOSITE, "<init>", "([L" + VALIDATOR + ";)V")
                    || one(entry.getValue().getFirst()) != allocation) continue;
            var array = one(entry.getValue().getLast());
            if (!(array instanceof TypeInsnNode args) || args.getOpcode() != ANEWARRAY || !args.desc.equals(VALIDATOR)) return false;
            // The compiler's varargs array must not be populated or changed through another alias.
            boolean standard = false;
            for (var use : flow.operands.entrySet()) {
                if (use.getKey() == entry.getKey() || use.getValue().stream().noneMatch(input -> input.contains(array))) continue;
                if (use.getKey().getOpcode() != AASTORE || one(use.getValue().getFirst()) != array) return false;
                var delegate = one(use.getValue().getLast());
                if (issuer(delegate)) standard = true;
                else if (!applicationValidator(delegate)) return false;
            }
            bound.add(allocation);
            bound.add(entry.getKey());
            return standard;
        }
        return false;
    }

    private boolean applicationValidator(AbstractInsnNode node) {
        if (!(node instanceof TypeInsnNode allocation) || allocation.getOpcode() != NEW) return false;
        var type = inventory.classes.get(allocation.desc);
        if (type == null || !type.interfaces.contains(VALIDATOR)) return false;
        boolean typed = false, bridge = false;
        for (var method : type.methods) {
            if (!method.name.equals("validate")) continue;
            var id = new Method(type.name, method.name, method.desc);
            if (method.desc.equals("(L" + JWT + ";)L" + RESULT + ";")) {
                typed = true;
                for (var instruction : method.instructions) {
                    if (matches(instruction, INVOKESTATIC, RESULT, "success", "()L" + RESULT + ";")) bound.add(instruction);
                }
            } else if ((method.access & ACC_BRIDGE) != 0 && method.desc.equals("(L" + OAUTH + "core/OAuth2Token;)L" + RESULT + ";")) {
                var flow = inventory.flow(id, method);
                if (flow == null) return false;
                // javac casts the validator parameter to Jwt. That is not an escape to every claim accessor.
                for (var entry : flow.operands.entrySet()) {
                    if (entry.getKey() instanceof TypeInsnNode cast && cast.getOpcode() == CHECKCAST && cast.desc.equals(JWT)
                            && Integer.valueOf(1).equals(flow.parameters.get(one(entry.getValue().getFirst())))) {
                        bound.add(cast);
                        bridge = true;
                    }
                }
            } else continue;
            inventory.validatorCallbacks.add(id);
        }
        return typed && bridge;
    }

    // All constructor callers and method references are known only after the inventory is linked.
    void verifyInjection() throws MojoFailureException {
        for (var node : injected) {
            var call = inventory.calls.get(node);
            var field = (FieldInsnNode) one(call.inputs().getFirst());
            if (!wired(field)) throw new MojoFailureException("SK006: " + call.site()
                    + " unbound JWT decoder field; inject a fresh decoder explicitly through a private constructor");
        }
    }

    private boolean wired(FieldInsnNode field) {
        var type = inventory.classes.get(field.owner);
        if (field.getOpcode() != GETFIELD || !field.desc.equals(FIELD) || type == null || (type.access & ACC_FINAL) == 0
                || inventory.dependencies.containsKey(field.owner) || type.visibleAnnotations != null
                || type.fields.stream().noneMatch(f -> f.name.equals(field.name) && f.desc.equals(FIELD) && f.visibleAnnotations == null
                && (f.access & (ACC_PRIVATE | ACC_FINAL | ACC_STATIC)) == (ACC_PRIVATE | ACC_FINAL))) return false;
        var constructors = type.methods.stream().filter(m -> m.name.equals("<init>")).toList();
        if (constructors.size() != 1) return false;
        var ctor = constructors.getFirst();
        if ((ctor.access & ACC_PRIVATE) == 0 || !ctor.desc.equals("(" + FIELD + ")V") || ctor.visibleAnnotations != null) return false;
        var id = new Method(type.name, ctor.name, ctor.desc);
        var flow = inventory.flows.get(id);
        var sites = inventory.callers.getOrDefault(id, List.of());
        if (sites.isEmpty() || sites.stream().anyMatch(site -> site.reference() || !inventory.beans.contains(site.caller())
                || inventory.dependencies.containsKey(site.caller().owner()) || !fresh(one(site.argument(0))))) return false;
        int assignments = 0;
        for (var node : ctor.instructions) {
            if (node instanceof FieldInsnNode write && write.getOpcode() == PUTFIELD && write.owner.equals(type.name)
                    && write.name.equals(field.name) && write.desc.equals(FIELD)) {
                var inputs = flow.operands.get(write);
                if (inputs == null || !Integer.valueOf(0).equals(flow.parameters.get(one(inputs.getFirst())))
                        || !Integer.valueOf(1).equals(flow.parameters.get(one(inputs.getLast())))) return false;
                assignments++;
            }
        }
        return assignments == 1;
    }

    private static AbstractInsnNode one(Set<AbstractInsnNode> values) {
        return values.size() == 1 ? values.iterator().next() : null;
    }

    private static boolean matches(AbstractInsnNode node, int opcode, String owner, String name, String desc) {
        return node instanceof MethodInsnNode call && call.getOpcode() == opcode && call.itf == (opcode == INVOKEINTERFACE)
                && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc);
    }
}
