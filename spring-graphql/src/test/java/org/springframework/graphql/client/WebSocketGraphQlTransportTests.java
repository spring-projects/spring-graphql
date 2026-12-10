/*
 * Copyright and licensing information for this source code can be found in
 * the NOTICE and LICENSE files distributed with this project.
 */

package org.springframework.graphql.client;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import graphql.GraphqlErrorBuilder;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.springframework.graphql.GraphQlRequest;
import org.springframework.graphql.GraphQlResponse;
import org.springframework.graphql.ResponseError;
import org.springframework.graphql.server.support.GraphQlWebSocketMessage;
import org.springframework.graphql.server.support.GraphQlWebSocketMessageType;
import org.springframework.graphql.support.DefaultGraphQlRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.codec.ClientCodecConfigurer;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.WebSocketClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * Tests for {@link WebSocketGraphQlTransport} using {@link TestWebSocketClient}
 * and {@link MockGraphQlWebSocketServer}.
 *
 * @author Rossen Stoyanchev
 */
class WebSocketGraphQlTransportTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(5);

	private static final CodecDelegate CODEC_DELEGATE = new CodecDelegate(ClientCodecConfigurer.create());


	private final MockGraphQlWebSocketServer mockServer = new MockGraphQlWebSocketServer();

	private final TestWebSocketClient webSocketClient = new TestWebSocketClient(this.mockServer);

	private final WebSocketGraphQlTransport transport = createTransport(this.webSocketClient);

	private final GraphQlResponse response1 = new ResponseMapGraphQlResponse(
			Collections.singletonMap("data", Collections.singletonMap("key1", "value1")));

	private final GraphQlResponse response2 = new ResponseMapGraphQlResponse(
			Collections.singletonMap("data", Collections.singletonMap("key2", "value2")));


	@Test
	void request() {
		GraphQlRequest request = this.mockServer.expectOperation("{Query1}").andRespond(this.response1);

		StepVerifier.create(this.transport.execute(request))
				.expectNext(this.response1).expectComplete()
				.verify(TIMEOUT);

		assertActualClientMessages(
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", request));
	}

	@Test
	void requestStream() {
		GraphQlRequest request = this.mockServer.expectOperation("{Sub1}").andStream(Flux.just(this.response1, response2));

		StepVerifier.create(this.transport.executeSubscription(request))
				.expectNext(this.response1, response2).expectComplete()
				.verify(TIMEOUT);

		assertActualClientMessages(
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", request));
	}

	@Test
	void requestError() {
		GraphQlRequest request = this.mockServer.expectOperation("{Query1}")
				.andRespondWithError(GraphqlErrorBuilder.newError().message("boo").build());

		StepVerifier.create(this.transport.execute(request))
				.consumeNextWith(result -> {
					assertThat(result.isValid()).isFalse();
					assertThat(result.getErrors()).extracting(ResponseError::getMessage).containsExactly("boo");
				})
				.expectComplete()
				.verify(TIMEOUT);

		assertActualClientMessages(
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", request));
	}

	@Test
	void requestStreamError() {
		GraphQlRequest request = this.mockServer.expectOperation("{Sub1}")
				.andStreamWithError(Flux.just(this.response1), GraphqlErrorBuilder.newError().message("boo").build());

		StepVerifier.create(this.transport.executeSubscription(request))
				.expectNext(this.response1)
				.expectErrorSatisfies(actualEx -> {
					List<ResponseError> errors = ((SubscriptionErrorException) actualEx).getErrors();
					assertThat(errors).extracting(ResponseError::getMessage).containsExactly("boo");
				})
				.verify(TIMEOUT);

		assertActualClientMessages(
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", request));
	}

	@Test
	void requestCancelled() {
		GraphQlRequest request = this.mockServer.expectOperation("{Query1}").andRespond(Mono.never());

		StepVerifier.create(this.transport.execute(request))
				.thenAwait(Duration.ofMillis(200))
				.thenCancel()
				.verify(TIMEOUT);

		assertActualClientMessages(
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", request));
	}

	@Test
	void requestStreamCancelled() {
		GraphQlRequest request = this.mockServer.expectOperation("{Sub1}")
				.andStream(Flux.just(this.response1).concatWith(Flux.never()));

		StepVerifier.create(this.transport.executeSubscription(request))
				.expectNext(this.response1)
				.thenAwait(Duration.ofMillis(200))
				.thenCancel()
				.verify(TIMEOUT);

		assertActualClientMessages(
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", request),
				GraphQlWebSocketMessage.complete("1"));
	}

	@Test
	void pingHandling() {

		TestWebSocketClient client = new TestWebSocketClient(new PingResponseHandler(this.response1));
		WebSocketGraphQlTransport transport = createTransport(client);

		StepVerifier.create(transport.execute(new DefaultGraphQlRequest("{Query1}")))
				.expectNext(this.response1)
				.expectComplete()
				.verify(TIMEOUT);

		assertActualClientMessages(client.getConnection(0),
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.pong(null),
				GraphQlWebSocketMessage.subscribe("1", new DefaultGraphQlRequest("{Query1}")));
	}

	@Test
	void webSocketControlFramesAreIgnored() {
		TestWebSocketClient client = new TestWebSocketClient(new ControlFrameResponseHandler(this.response1));
		WebSocketGraphQlTransport transport = createTransport(client);

		StepVerifier.create(transport.execute(new DefaultGraphQlRequest("{Query1}")))
				.expectNext(this.response1)
				.expectComplete()
				.verify(TIMEOUT);

		assertActualClientMessages(client.getConnection(0),
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", new DefaultGraphQlRequest("{Query1}")));
	}

	@Test
	void pingSending() {

		GraphQlRequest request = this.mockServer.expectOperation("{Sub1}").andStream(Flux.empty());

		WebSocketGraphQlTransport transport = new WebSocketGraphQlTransport(
				URI.create("/"), HttpHeaders.EMPTY, this.webSocketClient, ClientCodecConfigurer.create(),
				new WebSocketGraphQlClientInterceptor() { }, Duration.ofMillis(10));

		StepVerifier.create(transport.executeSubscription(request))
				.thenAwait(Duration.ofMillis(50))
				.thenCancel()
				.verify(TIMEOUT);

		List<GraphQlWebSocketMessage> messages =
				this.webSocketClient.getConnection(0).getClientMessages().stream()
						.map(CODEC_DELEGATE::decode).toList().subList(0, 4);

		assertThat(messages).containsExactly(
				GraphQlWebSocketMessage.connectionInit(null),
				GraphQlWebSocketMessage.subscribe("1", request),
				GraphQlWebSocketMessage.ping(null),
				GraphQlWebSocketMessage.ping(null));
	}

	@Test
	void start() {
		MockGraphQlWebSocketServer handler = new MockGraphQlWebSocketServer();
		handler.connectionInitHandler(payload -> Mono.just(Collections.singletonMap("key", payload.get("key") + "Ack")));

		TestWebSocketClient client = new TestWebSocketClient(handler);
		Map<String, String> initPayload = Collections.singletonMap("key", "valueInit");
		AtomicReference<Map<String, Object>> connectionAckRef = new AtomicReference<>();

		WebSocketGraphQlClientInterceptor interceptor = new WebSocketGraphQlClientInterceptor() {

			@Override
			public Mono<Object> connectionInitPayload() {
				return Mono.just(initPayload);
			}

			@Override
			public Mono<Void> handleConnectionAck(Map<String, Object> ackPayload) {
				connectionAckRef.set(ackPayload);
				return Mono.empty();
			}
		};


		WebSocketGraphQlTransport transport = new WebSocketGraphQlTransport(
				URI.create("/"), HttpHeaders.EMPTY, client, ClientCodecConfigurer.create(), interceptor, null);

		transport.start().block(TIMEOUT);

		assertThat(client.getConnection(0).isOpen()).isTrue();
		assertThat(connectionAckRef.get()).isEqualTo(Collections.singletonMap("key", "valueInitAck"));
		assertActualClientMessages(client.getConnection(0), GraphQlWebSocketMessage.connectionInit(initPayload));
	}

	@Test
	void stop() {

		// Start
		this.transport.start().block(TIMEOUT);
		assertThat(this.webSocketClient.getConnectionCount()).isEqualTo(1);
		assertThat(this.webSocketClient.getConnection(0).isOpen()).isTrue();

		// Stop
		this.transport.stop().block(TIMEOUT);
		assertThat(this.webSocketClient.getConnection(0).isOpen()).isFalse();
		assertThat(this.webSocketClient.getConnection(0).closeStatus().block(TIMEOUT)).isEqualTo(CloseStatus.GOING_AWAY);

		// New requests are rejected
		GraphQlRequest request = this.mockServer.expectOperation("{Query1}").andRespond(this.response1);
		StepVerifier.create(this.transport.execute(request))
				.expectErrorMessage("WebSocketGraphQlTransport has been stopped")
				.verify(TIMEOUT);

		// Start
		this.transport.start().block(TIMEOUT);
		assertThat(this.webSocketClient.getConnectionCount()).isEqualTo(2);
		assertThat(this.webSocketClient.getConnection(1).isOpen()).isTrue();

		// Requests allowed again
		request = this.mockServer.expectOperation("{Query1}").andRespond(this.response1);
		StepVerifier.create(this.transport.execute(request))
				.expectNext(this.response1).expectComplete()
				.verify(TIMEOUT);
	}

	@Test
	void sessionIsCachedUntilClosed() {

		GraphQlRequest request1 = this.mockServer.expectOperation("{Query1}").andRespond(this.response1);
		StepVerifier.create(this.transport.execute(request1)).expectNext(this.response1).expectComplete().verify(TIMEOUT);

		assertThat(this.webSocketClient.getConnectionCount()).isEqualTo(1);
		TestWebSocketConnection originalConnection = this.webSocketClient.getConnection(0);

		GraphQlRequest request2 = this.mockServer.expectOperation("{Query2}").andRespond(this.response2);
		StepVerifier.create(this.transport.execute(request2)).expectNext(this.response2).expectComplete().verify(TIMEOUT);

		assertThat(this.webSocketClient.getConnectionCount()).isEqualTo(1);
		assertThat(this.webSocketClient.getConnection(0)).isSameAs(originalConnection);

		// Close the connection
		originalConnection.closeServerSession(CloseStatus.NORMAL).block(TIMEOUT);

		request1 = this.mockServer.expectOperation("{Query1}").andRespond(this.response1);
		StepVerifier.create(this.transport.execute(request1)).expectNext(this.response1).expectComplete().verify(TIMEOUT);

		assertThat(this.webSocketClient.getConnectionCount()).isEqualTo(2);
		assertThat(this.webSocketClient.getConnection(1)).isNotSameAs(originalConnection);
	}

	@Test
	void errorOnConnect() {

		// Connection errors should be routed, no hanging on start

		IOException ex = new IOException("Connect failure");

		WebSocketClient client = mock(WebSocketClient.class);
		given(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
				.willReturn(Mono.error(ex));

		StepVerifier.create(createTransport(client).start())
				.expectErrorMessage(ex.getMessage())
				.verify(TIMEOUT);
	}

	@Test
	void errorBeforeConnectionAckWithStart() {

		// Errors before GraphQL session initialized should be routed, no hanging on start

		MockGraphQlWebSocketServer handler = new MockGraphQlWebSocketServer();
		handler.connectionInitHandler(initPayload -> Mono.error(new IllegalStateException("boo")));

		TestWebSocketClient client = new TestWebSocketClient(handler);
		String expectedMessage = "disconnected with CloseStatus[code=1002, reason=null]";

		StepVerifier.create(createTransport(client).start())
				.expectErrorSatisfies(ex -> assertThat(ex).hasMessageEndingWith(expectedMessage))
				.verify(TIMEOUT);
	}

	@Test // gh-1098
	void errorBeforeConnectionAckWithRequest() {

		// Errors before GraphQL session initialized should be routed, no hanging on start

		MockGraphQlWebSocketServer handler = new MockGraphQlWebSocketServer();
		handler.connectionInitHandler(initPayload -> Mono.error(new IllegalStateException("boo")));

		TestWebSocketClient client = new TestWebSocketClient(session -> session.close(CloseStatus.POLICY_VIOLATION));
		String expectedMessage = "disconnected with CloseStatus[code=1008, reason=null]";

		StepVerifier.create(createTransport(client).execute(new DefaultGraphQlRequest("{Query1}")))
				.expectErrorSatisfies(ex -> assertThat(ex).hasMessageEndingWith(expectedMessage))
				.verify(TIMEOUT);
	}

	@Test
	void errorDuringResponseHandling() {

		// Response handling errors that close the connection should terminate outstanding requests

		TestWebSocketClient client = new TestWebSocketClient(new UnexpectedResponseHandler());
		WebSocketGraphQlTransport transport = createTransport(client);

		String expectedMessage = "disconnected with CloseStatus[code=4400, reason=Invalid message]";

		StepVerifier.create(transport.execute(new DefaultGraphQlRequest("{Query1}")))
				.expectErrorSatisfies(ex -> assertThat(ex).hasMessageEndingWith(expectedMessage))
				.verify(TIMEOUT);
	}

	private static WebSocketGraphQlTransport createTransport(WebSocketClient client) {
		return new WebSocketGraphQlTransport(
				URI.create("/"), HttpHeaders.EMPTY, client, ClientCodecConfigurer.create(),
				new WebSocketGraphQlClientInterceptor() { }, null);
	}

	private void assertActualClientMessages(GraphQlWebSocketMessage... expectedMessages) {
		assertActualClientMessages(this.webSocketClient.getConnection(0), expectedMessages);
	}

	private void assertActualClientMessages(
			TestWebSocketConnection connection, GraphQlWebSocketMessage... expectedMessages) {

		List<GraphQlWebSocketMessage> actualMessages = connection.getClientMessages().stream()
				.map(CODEC_DELEGATE::decode)
				.collect(Collectors.toList());

		assertThat(actualMessages).containsExactly(expectedMessages);
	}


	/**
	 * Server handler that inserts a "ping" after the "connection_ack".
	 */
	private static class PingResponseHandler implements WebSocketHandler {

		private final GraphQlResponse response;

		private final CodecDelegate codecDelegate = new CodecDelegate(ClientCodecConfigurer.create());

		private PingResponseHandler(GraphQlResponse response) {
			this.response = response;
		}

		@Override
		public Mono<Void> handle(WebSocketSession session) {
			return session.send(session.receive()
					.flatMap(webSocketMessage -> {
						GraphQlWebSocketMessage message = this.codecDelegate.decode(webSocketMessage);
						return switch (message.resolvedType()) {
							case CONNECTION_INIT -> Flux.just(
									GraphQlWebSocketMessage.connectionAck(null),
									GraphQlWebSocketMessage.ping(null));
							case SUBSCRIBE -> Flux.just(GraphQlWebSocketMessage.next("1", this.response.toMap()));
							case PONG -> Flux.empty();
							default -> Flux.error(new IllegalStateException("Unexpected message: " + message));
						};
					})
					.map(graphQlMessage -> this.codecDelegate.encode(session, graphQlMessage))
			);
		}

	}


	/**
	 * Server handler that sends WebSocket PING and PONG control frames
	 * before and after the "connection_ack".
	 */
	private static class ControlFrameResponseHandler implements WebSocketHandler {

		private final GraphQlResponse response;

		private final CodecDelegate codecDelegate = new CodecDelegate(ClientCodecConfigurer.create());

		private ControlFrameResponseHandler(GraphQlResponse response) {
			this.response = response;
		}

		@Override
		public Mono<Void> handle(WebSocketSession session) {
			return session.send(session.receive()
					.flatMap(webSocketMessage -> {
						GraphQlWebSocketMessage message = this.codecDelegate.decode(webSocketMessage);
						return switch (message.resolvedType()) {
							case CONNECTION_INIT -> Flux.just(
									session.pongMessage(factory -> factory.allocateBuffer(0)),
									this.codecDelegate.encode(session, GraphQlWebSocketMessage.connectionAck(null)),
									session.pingMessage(factory -> factory.allocateBuffer(0)),
									session.pongMessage(factory -> factory.allocateBuffer(0)));
							case SUBSCRIBE -> Flux.just(this.codecDelegate.encode(session,
									GraphQlWebSocketMessage.next("1", this.response.toMap())));
							default -> Flux.error(new IllegalStateException("Unexpected message: " + message));
						};
					}));
		}

	}


	/**
	 * Server handler that returns an unexpected (client) message.
	 */
	private static class UnexpectedResponseHandler implements WebSocketHandler {

		private final CodecDelegate codecDelegate = new CodecDelegate(ClientCodecConfigurer.create());


		@Override
		public Mono<Void> handle(WebSocketSession session) {
			return session.send(session.receive().flatMap(webSocketMessage -> {

				GraphQlWebSocketMessage inputMessage = this.codecDelegate.decode(webSocketMessage);
				String id = inputMessage.getId();

				GraphQlWebSocketMessage outputMessage =
						(inputMessage.resolvedType() == GraphQlWebSocketMessageType.CONNECTION_INIT ?
								GraphQlWebSocketMessage.connectionAck(null) :
								GraphQlWebSocketMessage.subscribe(id, new DefaultGraphQlRequest("")));

				return Flux.just(this.codecDelegate.encode(session, outputMessage));
			}));
		}

	}

}
