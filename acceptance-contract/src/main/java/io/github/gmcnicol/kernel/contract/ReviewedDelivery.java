package io.github.gmcnicol.kernel.contract;

import io.github.gmcnicol.kernel.application.AuthorisationDeniedException;
import io.github.gmcnicol.kernel.application.AuthorisedDisclosures;
import io.github.gmcnicol.kernel.application.ReadRequest;
import io.github.gmcnicol.kernel.application.ReadSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** Synthetic trusted adapter. One instance owns one fixed recording endpoint, not a caller-supplied sink. */
final class ReviewedDelivery<P> {
    private final AuthorisedDisclosures disclosures;
    private final ReadSource<P> source;
    private final DisclosureDestination endpoint;
    private final Clock clock;
    private Grant<P> current;

    private record Grant<P>(ReadRequest<P> request, String purpose, Instant until) {}
    static final class Release<P> {
        private final Grant<P> grant;
        private final AuthorisedDisclosures.Prepared<P> lineage;

        private Release(Grant<P> grant, AuthorisedDisclosures.Prepared<P> lineage) {
            this.grant = grant;
            this.lineage = lineage;
        }
    }

    ReviewedDelivery(AuthorisedDisclosures disclosures, ReadSource<P> source, DisclosureDestination endpoint, Clock clock) {
        this.disclosures = disclosures;
        this.source = source;
        this.endpoint = endpoint;
        this.clock = clock;
    }

    // Fixture authority only. A replacement grant never revives previously queued work.
    synchronized void grant(ReadRequest<P> request, String purpose, Instant until) {
        current = new Grant<>(request, purpose, until);
    }

    synchronized void revoke() { current = null; }

    private void require(Grant<P> grant, ReadRequest<P> request, String purpose) {
        if (grant == null || grant != current || !grant.request().equals(request)
                || !grant.purpose().equals(purpose) || !clock.instant().isBefore(grant.until()))
            throw new AuthorisationDeniedException();
    }

    Release<P> prepare(ReadRequest<P> request, String purpose) {
        Grant<P> grant;
        synchronized (this) {
            grant = current;
            require(grant, request, purpose);
        }
        return new Release<>(grant, disclosures.prepare(request, source, purpose, Duration.ofSeconds(30)));
    }

    void send(Release<P> release, ReadRequest<P> request, String purpose, AuthorisedDisclosures.Formatter<P> formatter) {
        synchronized (this) { require(release.grant, request, purpose); }
        disclosures.send(release.lineage, request, purpose, source, formatter, bytes -> {
            synchronized (this) {
                require(release.grant, request, purpose);
                endpoint.send(bytes);
            }
        });
    }
}
