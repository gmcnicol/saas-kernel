package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.contract.HttpRouteContract.Registration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StorageReviewTests {
    @Test
    void requiresLifecycleProofForNewSurfaces() throws Exception {
        var method = getClass().getDeclaredMethod("requiresLifecycleProofForNewSurfaces");
        for (var route : List.of(new Registration("GET", "/records", method),
                new Registration("DELETE", "/subject", method), new Registration("POST", "/export", method),
                new Registration("POST", "/records", method))) {
            var failure = assertThrows(AssertionError.class, () -> StorageReview.storageOnly(List.of(), List.of(route)));
            assertEquals("SK007 unsupported lifecycle at " + route.verb() + " " + route.pattern() + " " + getClass().getName()
                    + "." + method.getName() + "; exercise authenticated export and erasure before claiming coverage", failure.getMessage());
        }
    }

    private String view() { return "view"; }
    private String alias() { return "view"; }
    private String other() { return "other"; }

    @Test
    void onlyAcceptsIdenticalPresentationCodeAndUnambiguousRoutes() throws Exception {
        var primary = new Registration("GET", "/view", getClass().getDeclaredMethod("view"));
        var reviewed = List.of("GET /view " + getClass().getName() + ".view");
        var alias = new Registration("GET", "/alias", getClass().getDeclaredMethod("alias"));
        StorageReview.storageOnly(reviewed, List.of(primary, alias));
        var different = new Registration("GET", "/alias", getClass().getDeclaredMethod("other"));
        var failure = assertThrows(AssertionError.class,
                () -> StorageReview.storageOnly(reviewed, List.of(primary, different)));
        assertTrue(failure.getMessage().startsWith("SK007 unsupported lifecycle at GET /alias "));
        var duplicate = assertThrows(AssertionError.class,
                () -> StorageReview.storageOnly(reviewed, List.of(primary, primary)));
        assertTrue(duplicate.getMessage().startsWith("SK007 ambiguous lifecycle at GET /view "));
    }

    @Test
    void reportsChangedAndMissingEffectsWithoutDefinitions() {
        String key = "column public.history.input";
        var reviewed = Map.of(key, "private-definition");
        StorageSchema.verify(reviewed, reviewed);
        var changed = assertThrows(AssertionError.class, () -> StorageSchema.verify(reviewed, Map.of(key, "other-definition")));
        assertEquals("SK007 unsupported storage effect at " + key + "; remove or review its ownership and lifecycle", changed.getMessage());
        var missing = assertThrows(AssertionError.class, () -> StorageSchema.verify(reviewed, Map.of()));
        assertEquals("SK007 missing reviewed storage at " + key + "; restore its reviewed definition", missing.getMessage());
    }
}
