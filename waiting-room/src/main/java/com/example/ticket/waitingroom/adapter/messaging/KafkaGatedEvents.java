package com.example.ticket.waitingroom.adapter.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.ConsumerSeekAware;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.waitingroom.domain.GatedEvents;
import com.example.ticket.waitingroom.domain.SaleStage;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What every instance knows of sales' Events, from the {@link EventSnapshot} records of the sales outbox topic. Each
 * instance reads every partition from offset 0 on start and keeps the latest snapshot per Event in memory: the state
 * is a few fields per Event, and a Redis loss cannot make an instance forget it. Order records on the same topic are
 * skipped.
 */
public class KafkaGatedEvents implements GatedEvents, ConsumerSeekAware {

	private static final Logger log = LoggerFactory.getLogger(KafkaGatedEvents.class);
	private static final JsonMapper JSON = JsonMapper.builder().build();

	private final Map<Long, Known> events = new ConcurrentHashMap<>();
	private final Clock clock;

	public KafkaGatedEvents(Clock clock) {
		this.clock = clock;
	}

	/** A group of its own per instance, so each instance gets every partition; it never commits an offset. */
	@KafkaListener(id = "waiting-room-events", topics = "${waiting-room.kafka.topic:ticket.sales.events.v1}",
			groupId = "waiting-room-#{T(java.util.UUID).randomUUID()}")
	public void onRecord(ConsumerRecord<String, String> record) {
		String payload = record.value();
		try {
			JsonNode type = payload == null ? null : JSON.readTree(payload).get("type");
			if (type != null && EventSnapshot.TYPE.equals(type.asString())) {
				apply(EventSnapshot.fromJson(payload));
			}
		}
		catch (RuntimeException e) {
			// Fails closed: an Event whose snapshot cannot be read stays unknown, so nobody can join its line.
			log.warn("skipped unreadable record at {}-{}@{}", record.topic(), record.partition(), record.offset(), e);
		}
	}

	/** Every assignment starts over from the beginning: the state is rebuilt, never resumed. */
	@Override
	public void onPartitionsAssigned(Map<TopicPartition, Long> assignments, ConsumerSeekCallback callback) {
		callback.seekToBeginning(assignments.keySet());
	}

	/** Keeps the snapshot with the highest eventVersion, whatever order the records come in. */
	void apply(EventSnapshot snapshot) {
		if (snapshot.status() == null) {
			throw new IllegalArgumentException("event status is missing");
		}
		var known = new Known(snapshot.eventVersion(), snapshot.gated(), snapshot.status(), snapshot.startsAt());
		events.merge(snapshot.eventId(), known, (old, now) -> now.version() > old.version() ? now : old);
	}

	@Override
	public Optional<SaleStage> stage(long eventId) {
		Known event = events.get(eventId);
		return event == null ? Optional.empty() : event.stage(clock.instant());
	}

	@Override
	public Collection<Long> onSale() {
		Instant now = clock.instant();
		return events.entrySet().stream()
			.filter(e -> e.getValue().stage(now).filter(SaleStage.ON_SALE::equals).isPresent())
			.map(Map.Entry::getKey)
			.toList();
	}

	private record Known(long version, boolean gated, EventSnapshot.Status status, Instant startsAt) {

		/** Selling stops by itself once the Event has started, as in sales. */
		Optional<SaleStage> stage(Instant now) {
			if (!gated) {
				return Optional.empty();
			}
			return switch (status) {
				case UPCOMING -> Optional.of(SaleStage.BEFORE_SALE);
				case ON_SALE -> startsAt == null || now.isBefore(startsAt) ? Optional.of(SaleStage.ON_SALE)
						: Optional.empty();
				case ENDED, CANCELLED -> Optional.empty();
			};
		}
	}
}
