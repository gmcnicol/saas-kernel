
    @MockitoSpyBean(name = "shippingHandler") TypedIntentHandler<?, ?, ?> shippingHandler;
    @MockitoSpyBean(name = "shipProjector") TypedEventProjector<?, ?> shipProjector;
    private UUID shippingOffer;

    @Override public List<ActionType<?, ?, ?>> actions(String route) {
        return route.startsWith("GET ") ? actions() : List.of(LedgerlingActions.RECORD_RECORDS_RECEIVED,
                LedgerlingActions.START_PREPARATION, ShippingActions.SHIP);
    }

    private Scenario shipping(String route) {
        var owner = owner();
        String tenant = "tenant-http";
        String id = "http-parcel";
        var actor = new Principal("Staff", "accountant");
        if (shippingOffer == null) {
            owner.update("INSERT INTO parcel(tenant_id, parcel_id) VALUES (?, ?)", tenant, id);
            var key = new ParcelId(id);
            var snapshot = kernel.evaluate(new TypedProjectedState<>(tenant, new TypedSubject<>(ParcelId.TYPE, key),
                    1, ParcelProjection.TYPE, new ParcelProjection(key, false, false)), Instant.now());
            snapshots.put(id, snapshot.id());
            shippingOffer = kernel.authorise(tenant, snapshot.id(), actor, Instant.now(), ParcelProjection.TYPE)
                    .actionOffers().getFirst().id();
        }
        var intent = UUID.randomUUID();
        var payload = Map.of("intentId", intent.toString(), "actionType", ShippingActions.SHIP.qualifiedName(),
                "payloadType", ShipParcel.TYPE.qualifiedName(), "payloadVersion", "1",
                "trackingCode", "shipment-" + intent, "express", "true");
        String path = route.split(";", 2)[0].substring(5).replace("{offerId}", shippingOffer.toString());
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + path))
                .header("Authorization", basic("accountant"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(payload))).build();
        return new Scenario(request, tenant, actor, id, snapshots.get(id), shippingOffer, intent, "parcel", "shipment",
                offered -> List.of("event: accepted\ndata: " + intent + "\n\n"),
                stale -> assertThat(owner.update("UPDATE parcel SET state_version=? WHERE tenant_id=? AND parcel_id=?",
                        stale ? 2 : 1, tenant, id)).isOne(),
                () -> org.mockito.Mockito.doThrow(new RetryableIntentException("once")).doCallRealMethod()
                        .when(shippingHandler).handle(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                                org.mockito.ArgumentMatchers.any()),
                applied -> assertThat(owner.queryForObject("SELECT packed=? AND sent=? AND state_version=? "
                        + "FROM parcel WHERE tenant_id=? AND parcel_id=?", Boolean.class,
                        applied, applied, applied ? 3 : 1, tenant, id)).isTrue(),
                new ExpectedState(Map.of("packed", true, "sent", true),
                        Map.of("tracking_code", "shipment-" + intent, "express", true)));
    }
