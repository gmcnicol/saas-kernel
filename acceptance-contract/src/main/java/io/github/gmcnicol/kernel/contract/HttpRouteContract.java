package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.application.ActionType;
import io.github.gmcnicol.kernel.application.Kernel;
import io.github.gmcnicol.kernel.application.Principal;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/** The adapter supplies domain inputs and expected rendering; the library drives HTTP, JDBC and the worker. */
public interface HttpRouteContract {
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @interface Covers { String[] value(); }

    record Registration(String verb, String pattern, Method handler, String conditions) {
        public Registration(String verb, String pattern, Method handler) {
            this(verb, pattern, handler, "");
        }

        public String key() { return verb + " " + pattern + conditions; }
    }
    record Dispatch(Method handler, String actor) {}
    record ExpectedState(java.util.Map<String, Object> projectionChanges, java.util.Map<String, Object> candidate) {}
    record Scenario(HttpRequest request, String tenant, Principal actor, String subject, UUID snapshot,
                    UUID offer, UUID intent, String projectionTable, String candidateTable,
                    Function<UUID, List<String>> expectedBodies, Consumer<Boolean> staleSource, Runnable failOnce,
                    Consumer<Boolean> checkState, ExpectedState expectedState) {}

    List<Registration> registeredRoutes();
    int applicationPort();
    String otherTenantAuthorization();
    String otherActorAuthorization();
    String otherActorId();
    Dispatch takeDispatch();
    ConfigurableApplicationContext application();
    JdbcTemplate owner();
    List<ActionType<?, ?, ?>> actions();
    default List<ActionType<?, ?, ?>> actions(String route) { return actions(); }
    Scenario prepare(String route, ActionType<?, ?, ?> action);
    Runnable failAfterProjection(ActionType<?, ?, ?> action);

    @Test default void checksEveryProtectedRoute() throws Exception {
        var routes = new TreeSet<>(Set.of(getClass().getAnnotation(Covers.class).value()));
        boolean enabled = Boolean.getBoolean("kernel.conformance");
        var before = enabled ? registrations() : new TreeMap<String, String>();
        var observed = new ArrayList<String>();
        assertFalse(routes.isEmpty() || actions().isEmpty(), "SK009: supply HTTP operations");
        var probe = new HttpOperationProof(this, owner(), application().getBean(Kernel.class));
        for (String route : routes) {
            var actions = actions(route).stream().sorted(Comparator.comparing(ActionType::qualifiedName)).toList();
            assertFalse(actions.isEmpty(), "SK009: route lacks applicable Actions");
            for (var action : enabled ? actions : List.of(actions.getFirst())) {
                try {
                    observed.add(probe.exercise(route, action, prepare(route, action), enabled));
                } catch (AssertionError | Exception failure) {
                    // Neither a response, SQL values nor exception text may be attached to evidence.
                    fail((failure instanceof HttpOperationProof.Violation ? failure.getMessage() : "SK009: unexpected operation result")
                            + " for " + route + " " + action.qualifiedName() + "; check handler, response and durable effects");
                }
            }
        }
        if (enabled) {
            assertTrue(before.equals(registrations()), "SK006: HTTP registrations changed during the route checks");
            ContractListener.observedOperations(before + observed.toString());
        }
    }

    private TreeMap<String, String> registrations() {
        var methods = new TreeMap<String, String>();
        for (var mapping : registeredRoutes()) {
            assertNull(methods.put(mapping.key(), identity(mapping.handler())), "SK006: ambiguous HTTP registration");
        }
        return methods;
    }

    static String identity(Method handler) {
        return handler.getDeclaringClass().getName() + "." + handler.getName()
                + java.lang.invoke.MethodType.methodType(handler.getReturnType(), handler.getParameterTypes()).descriptorString();
    }
}
