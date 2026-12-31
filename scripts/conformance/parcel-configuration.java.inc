
    @Bean
    TypedAuthorisationModel<ParcelProjection> parcelAuthorisation() {
        return new TypedAuthorisationModel<>(ParcelProjection.TYPE, Set.of(ParcelProjection.PACKED), Set.of());
    }

    @Bean
    TypedApplicabilityPolicy<ParcelProjection> shippingPolicy() {
        return ShippingActions.SHIP.bindApplicability((parcel, facts) -> !parcel.packed() && !parcel.sent());
    }

    @Bean
    TypedIntentHandler<ParcelProjection, ShipParcel, ShippingEvent> shippingHandler() {
        return ShippingActions.SHIP.bindHandler((intent, payload, parcel) -> List.of(
                new TypedStateTransition<>(new ParcelPacked(parcel.parcelId()),
                        new ParcelProjection(parcel.parcelId(), true, false)),
                new TypedStateTransition<>(new ParcelSent(parcel.parcelId()),
                        new ParcelProjection(parcel.parcelId(), true, true))));
    }

    @Bean
    TypedEventProjector<ParcelProjection, ParcelPacked> packProjector(JdbcTemplate jdbc) {
        return ShippingActions.SHIP.bindProjector(ParcelPacked.TYPE, transition -> {
            if (jdbc.update("UPDATE parcel SET packed=true, state_version=state_version+1 "
                    + "WHERE tenant_id=? AND parcel_id=? AND NOT packed", transition.tenantId(),
                    transition.resultingProjection().parcelId().value()) != 1) throw new IllegalStateException();
        });
    }

    @Bean
    TypedEventProjector<ParcelProjection, ParcelSent> shipProjector(JdbcTemplate jdbc) {
        return ShippingActions.SHIP.bindProjector(ParcelSent.TYPE, transition -> {
            if (jdbc.update("UPDATE parcel SET sent=true, state_version=state_version+1 "
                    + "WHERE tenant_id=? AND parcel_id=? AND packed AND NOT sent", transition.tenantId(),
                    transition.resultingProjection().parcelId().value()) != 1) throw new IllegalStateException();
            if (jdbc.update("UPDATE shipment SET applied=true WHERE tenant_id=? AND intent_id=? AND NOT applied",
                    transition.tenantId(), transition.intentId()) != 1) throw new IllegalStateException();
        });
    }
