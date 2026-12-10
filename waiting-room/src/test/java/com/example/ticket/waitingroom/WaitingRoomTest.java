package com.example.ticket.waitingroom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.LongFunction;

import org.junit.jupiter.api.Test;

import com.example.ticket.security.AdmissionToken;
import com.example.ticket.waitingroom.adapter.token.RsaAdmissionTokens;
import com.example.ticket.waitingroom.domain.GatedEvents;
import com.example.ticket.waitingroom.domain.Line;
import com.example.ticket.waitingroom.domain.NotGatedException;
import com.example.ticket.waitingroom.domain.Place;
import com.example.ticket.waitingroom.domain.SaleStage;
import com.example.ticket.waitingroom.domain.WaitingRoom;
import com.example.ticket.waitingroom.domain.WaitingRoomUnavailableException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.SignedJWT;

/** The Waiting Room's own rules, in-process: the line and the gated Events are scripted, the signer is real. */
class WaitingRoomTest {

	private static final String ISSUER = "http://waiting-room:8080";

	private final RSAKey key = RsaAdmissionTokens.signingKey("");
	private final List<Long> admitted = new ArrayList<>();
	private Place place = new Place.Waiting(0);
	private Optional<SaleStage> stage = Optional.of(SaleStage.ON_SALE);
	private Collection<Long> onSale = List.of();
	private LongFunction<Integer> admit = event -> 0;

	private final Line line = new Line() {
		@Override
		public Place join(long eventId, long customerId, boolean beforeSale, String address) {
			return place;
		}

		@Override
		public Optional<Place> find(long eventId, long customerId) {
			return Optional.of(place);
		}

		@Override
		public int admit(long eventId) {
			admitted.add(eventId);
			return admit.apply(eventId);
		}
	};

	private final GatedEvents events = new GatedEvents() {
		@Override
		public Optional<SaleStage> stage(long eventId) {
			return stage;
		}

		@Override
		public Collection<Long> onSale() {
			return onSale;
		}
	};

	private WaitingRoom room(double perSecond) {
		return new WaitingRoom(events, line, new RsaAdmissionTokens(key, ISSUER, Clock.systemUTC()), perSecond);
	}

	@Test
	void retryAfterIsTheTimeToOurTurnClampedToOneToFiveSeconds() {
		var room = room(2);
		assertThat(waiting(room, 0)).isEqualTo(1); // 0.5 s, up to the floor
		assertThat(waiting(room, 3)).isEqualTo(2); // (3 + 1) / 2
		assertThat(waiting(room, 4)).isEqualTo(3); // 2.5 s rounds up
		assertThat(waiting(room, 1_000)).isEqualTo(5); // the cap
	}

	@Test
	void admittedStandingCarriesATokenForThatCustomerAndEventExpiringOnAWholeSecond() throws Exception {
		place = new Place.Admitted(Instant.parse("2099-01-01T00:00:00.789Z"));
		var standing = room(20).standing(7, 42);

		Instant expires = Instant.parse("2099-01-01T00:00:00Z");
		assertThat(standing.admitted()).isTrue();
		assertThat(standing.admissionExpiresAt()).isEqualTo(expires);
		assertThat(SignedJWT.parse(standing.admissionToken()).getJWTClaimsSet().getExpirationTime().toInstant())
			.isEqualTo(expires);
		var verifier = AdmissionToken.verifier(new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK())), ISSUER);
		assertThat(verifier.admits(standing.admissionToken(), 7, 42)).isTrue();
		assertThat(verifier.admits(standing.admissionToken(), 8, 42)).isFalse();
		assertThat(verifier.admits(standing.admissionToken(), 7, 43)).isFalse();
	}

	@Test
	void admitDueSumsTheRoundsAndStopsWhenTheStoreIsDown() {
		onSale = List.of(1L, 2L, 3L);
		admit = event -> 2;
		assertThat(room(20).admitDue()).isEqualTo(6);

		admitted.clear();
		admit = event -> {
			if (event == 2) {
				throw new WaitingRoomUnavailableException();
			}
			return 2;
		};
		assertThat(room(20).admitDue()).isEqualTo(2);
		assertThat(admitted).containsExactly(1L, 2L); // 3 is not tried this round
	}

	@Test
	void eventThatIsNotGatedHasNoWaitingRoom() {
		stage = Optional.empty();
		assertThatThrownBy(() -> room(20).join(1, 42, "10.0.0.1")).isInstanceOf(NotGatedException.class);
	}

	private long waiting(WaitingRoom room, long ahead) {
		place = new Place.Waiting(ahead);
		return room.standing(1, 42).retryAfterSeconds();
	}
}
