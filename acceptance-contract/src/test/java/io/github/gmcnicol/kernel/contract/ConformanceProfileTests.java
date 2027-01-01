package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConformanceProfileTests {
    @TempDir Path root;
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final String ID = """
            schema=1
            application=example:workflow
            profile=workflow
            version=1.0
            rules=SK001-SK009/0.4.5
            """;
    private static final String PROFILE = ID + """
            projection=example.Projection
            catalogue=postgres18-replay-rls-v1
            lifecycle=pending-promote-discard-cascade
            receipts=references-only
            export=storage-only
            erasure=storage-only
            downstream=not-qualified
            exceptions=none
            cutover=2
            migrations=1,2
            predecessors=1
            scope=state,history,id,applied,other,PRIVATE
            routes=GET /work example.Controller.show
            index=%1$s
            policy=%1$s
            1=V1__state.sql 123 %1$s
            2=V2__history.sql 456 %1$s
            """.formatted("a".repeat(64));

    private String issue(String id, String profile) throws IOException {
        Files.writeString(root.resolve("profile.properties"), profile);
        var approval = id + """
                purpose=application
                authority=reviewer
                provenance=review-1
                from=2026-12-01T00:00:00Z
                until=2027-01-01T00:00:00Z
                sha256=%s
                """.formatted(ConformanceProfile.hash(profile.getBytes()));
        Files.writeString(root.resolve("approval.properties"), approval);
        return ConformanceProfile.hash(approval.getBytes());
    }

    private void rejects(String pin) {
        var error = assertThrows(AssertionError.class, () -> ConformanceProfile.load(root, pin, "application", NOW));
        assertTrue(error.getMessage().startsWith("SK007 ") && error.getMessage().contains("requalify"));
    }

    @Test void onlyOneExactIndependentlyPinnedPair() throws IOException {
        rejects(null);
        rejects("0".repeat(64));
        var pin = issue(ID, PROFILE);
        assertTrue(ConformanceProfile.load(root, pin, "application", NOW).binding().startsWith(pin));
        rejects("0".repeat(64));
        Files.writeString(root.resolve("profile.properties"), PROFILE + "\n");
        rejects(pin);
        issue(ID, PROFILE + "\n");
        rejects(pin);
        issue(ID, PROFILE);
        Files.writeString(root.resolve("other.properties"), PROFILE);
        rejects(pin);
    }

    @Test void scopedProfilesRequireUnambiguousOwnersAndExplicitUpgradeObligations() throws IOException {
        String v2 = ID.replace("schema=1", "schema=2");
        String two = PROFILE.replace(ID, v2).replace("projection=example.Projection\n", "")
                .replace("scope=", "scope.example.Projection=").replace("cutover=2", "cutover=none")
                + "scope.example.Parcel=parcel,shipment,parcel_id,applied,other,PRIVATE\n"
                + "history.1=" + String.join(" ", java.util.Collections.nCopies(3, "a".repeat(64))) + "\n";
        var review = ConformanceProfile.load(root, issue(v2, two), "application", NOW);
        assertEquals("shipment", review.scope("example.Parcel")[1]);
        assertThrows(AssertionError.class, () -> review.scope("example.Missing"));
        assertEquals("history", review.scope("example.Projection")[1]);
        for (String broken : List.of(two.replace("history.1=", "absent="), two.replace("parcel,shipment", "parcel,history"),
                two.replace("parcel,shipment", "history,shipment"), two.replace("parcel,shipment", "other,shipment"),
                two.replace("parcel_id,applied,other,PRIVATE", "parcel_id,applied,other,WORKER_INSERT"),
                two.replace("parcel_id", "parcel.id"), two.replace("predecessors=1", "predecessors=none"),
                two.replace("cutover=none\n", ""), two.replace("cutover=none", "cutover=2"),
                two.replace("scope.example.Parcel=", "scope.example.Projection="))) rejects(issue(v2, broken));
        String first = two.replace("migrations=1,2", "migrations=1").replace("predecessors=1", "predecessors=none")
                .replaceAll("(?m)^(2|history\\.1)=.*$", "");
        assertTrue(ConformanceProfile.load(root, issue(v2, first), "application", NOW).scoped());
        rejects(issue(v2, first.replace("predecessors=none\n", "")));
    }

    @Test void evenPinnedReviewsCannotChangeRulesOrWaiveInvariants() throws IOException {
        for (String change : List.of("schema=2", "version=2.0", "rules=SK001/0.4.5", "exceptions=waive",
                "receipts=payload", "erasure=optional", "lifecycle=archive", "predecessors=1,1", "predecessors=2",
                "predecessors=9", "migrations=2,1", "downstream=qualified")) {
            String field = "(?m)^" + change.split("=")[0] + "=.*$";
            rejects(issue(ID.replaceAll(field, change), PROFILE.replaceAll(field, change)));
        }
        rejects(issue(ID, PROFILE.replace("example:workflow", "example:other")));
        rejects(issue(ID, PROFILE.replace("profile=workflow", "profile=different")));
        rejects(issue(ID, PROFILE.replace("version=1.0", "version=1.1")));
        rejects(issue(ID, PROFILE + "schema=1\n"));
        rejects(issue(ID + "version=1.0\n", PROFILE));
        rejects(issue(ID, PROFILE + "waiver=true\n"));
    }

    @Test void validityAndPurposeAreMandatory() throws IOException {
        var pin = issue(ID, PROFILE);
        assertThrows(AssertionError.class, () -> ConformanceProfile.load(root, pin, "fixture", NOW));
        assertThrows(AssertionError.class, () -> ConformanceProfile.load(root, pin, "application", NOW.minusSeconds(1)));
        assertThrows(AssertionError.class, () -> ConformanceProfile.load(root, pin, "application", Instant.parse("2027-01-01T00:00:00Z")));
    }
}
