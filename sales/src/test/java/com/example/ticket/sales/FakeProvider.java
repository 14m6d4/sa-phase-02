package com.example.ticket.sales;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

/**
 * Stands in for payment-stub with the same API: POST /charges/{key} captures once per key, POST
 * /charges/{key}/void voids it. Tests set {@link #delayMillis}, {@link #failing} and {@link #onCharge}.
 */
final class FakeProvider {

	static final String url;
	/** Charge status by key (the Order id): CAPTURED or VOIDED. */
	static final Map<Long, String> charges = new ConcurrentHashMap<>();
	/** How many keys were captured: a repeated key charges nothing more. */
	static final AtomicInteger captures = new AtomicInteger();
	static volatile long delayMillis;
	static volatile boolean failing;
	/** Runs inside a charge call, before it answers: lets a test change the world while the provider works. */
	static volatile Runnable onCharge = () -> {
	};
	/** Runs inside a void call, before it answers. */
	static volatile Runnable onVoid = () -> {
	};

	static {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
			server.createContext("/charges/", exchange -> {
				try {
					Thread.sleep(delayMillis);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				String[] path = exchange.getRequestURI().getPath().split("/");
				long key = Long.parseLong(path[2]);
				int status = 200;
				if (failing) {
					status = 503;
				}
				else if (path.length > 3 && path[3].equals("void")) {
					onVoid.run();
					charges.put(key, "VOIDED");
				}
				else {
					onCharge.run();
					if (charges.putIfAbsent(key, "CAPTURED") == null) {
						captures.incrementAndGet();
					}
				}
				exchange.sendResponseHeaders(status, -1);
				exchange.close();
			});
			server.start();
			url = "http://localhost:" + server.getAddress().getPort();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	static void reset() {
		charges.clear();
		captures.set(0);
		delayMillis = 0;
		failing = false;
		onCharge = () -> {
		};
		onVoid = () -> {
		};
	}

	private FakeProvider() {
	}
}
