    // Run only when preparing new synthetic review material, never as a source of trusted pins.
    @org.junit.jupiter.api.Test void captureHistory() throws Exception {
        var db = database();
        for (String status : List.of("SUCCEEDED", "STALE", "PENDING")) {
            for (var sample : samples()) {
                String tenant = "prior-" + status + "-" + sample.column();
                seed(db, sample, tenant, "prior");
                var id = kernel.accept(offer(sample, tenant, "prior"), UUID.randomUUID(), sample.payload()).id();
                if (status.equals("PENDING")) continue;
                if (status.equals("STALE")) db.update("UPDATE ledger_filing_projection SET state_version=2 WHERE tenant_id=?", tenant);
                var result = kernel.processNext(Instant.now()).orElseThrow();
                if (!result.id().equals(id) || !result.status().name().equals(status)) throw new AssertionError();
            }
        }
        var lines = new java.util.ArrayList<String>();
        for (String table : List.of("public.ledger_filing_projection", "public.ledger_filing_change",
                "kernel.typed_projected_state", "kernel.typed_evaluation_snapshot", "kernel.typed_action_offer",
                "kernel.typed_intent", "kernel.typed_intent_audit", "kernel.typed_event")) {
            lines.add(table + "\t" + db.queryForObject("SELECT jsonb_agg(t ORDER BY to_jsonb(t))::text FROM " + table
                    + " t WHERE tenant_id LIKE 'prior-%'", String.class));
        }
        java.nio.file.Files.write(java.nio.file.Path.of("target/history-v1.tsv"), lines);
    }
