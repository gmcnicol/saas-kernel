    @Test
    void approvesProjectAndStartsDeliveryWithSharedHistory() {
        String tenant = "pipeline", id = "project-42";
        var actor = new Principal("Staff", "manager");
        Instant due = Instant.parse("2040-10-15T09:00:00Z");
        Instant approval = due.minusSeconds(90).plusNanos(123456789);
        seedProject(tenant, id, due, true, false);
        var approve = ProjectActions.APPROVE_PROJECT.candidate(new ApproveProjectCandidateV1(approval));
        var start = ProjectActions.START_DELIVERY.candidate(new StartDeliveryCandidateV1(true));
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        for (int version = 1; version <= 2; version++) {
            var project = projects.projection(tenant, id);
            assertThat(project.approvalPending()).isEqualTo(version == 1);
            assertThat(project.deliveryStarted()).isFalse();
            var snapshot = kernel.evaluate(new TypedProjectedState<>(tenant,
                    new TypedSubject<>(ProjectId.TYPE, project.projectId()), version,
                    ProjectProjection.TYPE, project), due.plusSeconds(version));
            Instant at = due.plusSeconds(version);
            var offers = kernel.authorise(tenant, snapshot.id(), actor, at, ProjectProjection.TYPE).actionOffers();
            var candidate = version == 1 ? approve : start;
            var intent = version == 1 ? first : second;
            assertThat(offers).hasSize(1);
            assertThat(offers.getFirst().actionType()).isSameAs(candidate.actionType());
            new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                    kernel.execute(tenant, actor, offers.getFirst().id(), intent, candidate, at));
            var receipt = kernel.findIntentEvents(tenant, intent);
            assertThat(receipt).hasSize(1);
            assertThat(receipt.getFirst().eventType()).isEqualTo(candidate.actionType().eventTypes().getFirst().qualifiedName());
            assertThat(receipt.getFirst().resultingStateVersion()).isEqualTo(version + 1L);
        }
        var delivered = projects.projection(tenant, id);
        assertThat(delivered.deliveryStarted()).isTrue();
        record Change(UUID intent, String kind, String approvedAt, Boolean confirmed, boolean applied) {}
        assertThat(admin().query("""
                SELECT intent_id, change_kind, approved_at, confirmed, applied
                FROM shared_history WHERE tenant_id = ? AND project_id = ?
                """, (row, n) -> new Change(row.getObject(1, UUID.class), row.getString(2), row.getString(3),
                        row.getObject(4, Boolean.class), row.getBoolean(5)), tenant, id))
                .containsExactlyInAnyOrder(new Change(first, "PROJECT_APPROVED", approval.toString(), null, true),
                        new Change(second, "DELIVERY_STARTED", null, true, true));
        // Neither the candidate nor the Project's client reference belongs in Kernel evidence.
        assertThat(admin().queryForList("""
                SELECT jsonb_build_array(i, e)::text FROM kernel.typed_intent i
                JOIN kernel.typed_event e ON e.tenant_id = i.tenant_id AND e.intent_id = i.id
                WHERE i.tenant_id = ? AND i.subject_id = ?
                """, String.class, tenant, id)).hasSize(2)
                .allSatisfy(row -> assertThat(row).doesNotContain(approval.toString(), delivered.clientReference().value(),
                        "payload_content", "event_content", "projection_content"));
    }
