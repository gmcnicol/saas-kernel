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
                new Registration("DELETE", "/subject", method), new Registration("POST", "/export", method))) {
            var failure = assertThrows(AssertionError.class, () -> StorageReview.storageOnly(List.of(), List.of(route)));
            assertEquals("SK007 unsupported lifecycle at " + route.verb() + " " + route.pattern() + " " + getClass().getName()
                    + "." + method.getName() + "; exercise authenticated export and erasure before claiming coverage", failure.getMessage());
        }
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
