/*
 * Copyright and licensing information for this source code can be found in
 * the NOTICE and LICENSE files distributed with this project.
 */

package org.springframework.graphql.server.webflux;

import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import graphql.ExecutionResult;
import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.graphql.execution.ErrorType;
import org.springframework.graphql.execution.SubscriptionPublisherException;
import org.springframework.graphql.server.WebGraphQlHandler;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.server.WebSocketGraphQlInterceptor;
import org.springframework.graphql.server.WebSocketGraphQlRequest;
import org.springframework.graphql.server.WebSocketSessionInfo;
import org.springframework.graphql.server.support.GraphQlWebSocketMessage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.codec.CodecConfigurer;
import org.springframework.util.Assert;
import org.springframework.util.CollectionUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.server.ServerWebExchange;

/**
 * WebSocketHandler for GraphQL based on
 * <a href="https://github.com/enisdenjo/graphql-ws/blob/master/PROTOCOL.md">GraphQL Over
 * WebSocket Protocol</a> and for use in a Spring WebFlux application.
 *
 * @author Rossen Stoyanchev
 * @since 1.0.0
 */
@RegisterReflectionForBinding(GraphQlWebSocketMessage.class)
public class GraphQlWebSocketHandler implements WebSocketHandler, CorsConfigurationSource {

	private static final Log logger = LogFactory.getLog(GraphQlWebSocketHandler.class);

	private static final List<String> SUB_PROTOCOL_LIST = Arrays.asList("graphql-transport-ws", "graphql-ws");


	private final WebGraphQlHandler graphQlHandler;

	private final WebSocketGraphQlInterceptor webSocketInterceptor;

	private final WebSocketCodecDelegate codecDelegate;

	private final Duration initTimeoutDuration;

	private final @Nullable Duration keepAliveDuration;

	private final @Nullable CorsConfiguration corsConfiguration;

	private final int maxSubscriptionsPerSession;


	/**
	 * Create a new instance.
	 * @param graphQlHandler common handler for GraphQL over WebSocket requests
	 * @param codecConfigurer codec configurer for JSON encoding and decoding
	 * @param connectionInitTimeout how long to wait after the establishment of
	 * the WebSocket for the {@code "connection_ini"} message from the client.
	 * @deprecated since 2.1.0 in favor of {@link #builder(WebGraphQlHandler, CodecConfigurer, Duration)}
	 */
	@Deprecated(since = "2.1.0", forRemoval = true)
	public GraphQlWebSocketHandler(
			WebGraphQlHandler graphQlHandler, CodecConfigurer codecConfigurer, Duration connectionInitTimeout) {

		this(graphQlHandler, codecConfigurer, connectionInitTimeout, null);
	}

	/**
	 * Create a new instance.
	 * @param graphQlHandler common handler for GraphQL over WebSocket requests
	 * @param codecConfigurer codec configurer for JSON encoding and decoding
	 * @param connectionInitTimeout how long to wait after the establishment of
	 * the WebSocket for the {@code "connection_ini"} message from the client.
	 * @param keepAliveDuration how frequently to send ping messages when no
	 * other messages are sent
	 * @since 1.3.0
	 * @deprecated since 2.1.0 in favor of {@link #builder(WebGraphQlHandler, CodecConfigurer, Duration)}
	 */
	@Deprecated(since = "2.1.0", forRemoval = true)
	public GraphQlWebSocketHandler(
			WebGraphQlHandler graphQlHandler, CodecConfigurer codecConfigurer,
			Duration connectionInitTimeout, @Nullable Duration keepAliveDuration) {

		this(graphQlHandler, codecConfigurer, connectionInitTimeout, keepAliveDuration, new CorsConfiguration());
	}

	/**
	 * Create a new instance.
	 * @param graphQlHandler common handler for GraphQL over WebSocket requests
	 * @param codecConfigurer codec configurer for JSON encoding and decoding
	 * @param connectionInitTimeout how long to wait after the establishment of
	 * the WebSocket for the {@code "connection_ini"} message from the client.
	 * @param keepAliveDuration how frequently to send ping messages when no
	 * other messages are sent
	 * @param corsConfiguration the CORS configuration to use, a {@code null}
	 * configuration means no CORS check.
	 * @since 1.4.6
	 * @deprecated since 2.1.0 in favor of {@link #builder(WebGraphQlHandler, CodecConfigurer, Duration)}
	 */
	@Deprecated(since = "2.1.0", forRemoval = true)
	public GraphQlWebSocketHandler(
			WebGraphQlHandler graphQlHandler, CodecConfigurer codecConfigurer,
			Duration connectionInitTimeout, @Nullable Duration keepAliveDuration,
			@Nullable CorsConfiguration corsConfiguration) {

		this(graphQlHandler, codecConfigurer, connectionInitTimeout, keepAliveDuration, corsConfiguration, -1);
	}

	private GraphQlWebSocketHandler(
			WebGraphQlHandler graphQlHandler, CodecConfigurer codecConfigurer,
			Duration connectionInitTimeout, @Nullable Duration keepAliveDuration,
			@Nullable CorsConfiguration corsConfiguration, int maxSubscriptionsPerSession) {

		Assert.notNull(graphQlHandler, "WebGraphQlHandler is required");

		this.graphQlHandler = graphQlHandler;
		this.webSocketInterceptor = this.graphQlHandler.getWebSocketInterceptor();
		this.codecDelegate = new WebSocketCodecDelegate(codecConfigurer);
		this.initTimeoutDuration = connectionInitTimeout;
		this.keepAliveDuration = keepAliveDuration;
		this.corsConfiguration = corsConfiguration;
		this.maxSubscriptionsPerSession = maxSubscriptionsPerSession;
	}

	/**
	 * Create a builder for a {@code GraphQlWebSocketHandler}.
	 * @param graphQlHandler common handler for GraphQL over WebSocket requests
	 * @param codecConfigurer codec configurer for JSON encoding and decoding
	 * @param connectionInitTimeout how long to wait after the establishment of
	 * the WebSocket for the {@code "connection_ini"} message from the client.
	 * @since 2.1.0
	 */
	public static Builder builder(
			WebGraphQlHandler graphQlHandler, CodecConfigurer codecConfigurer, Duration connectionInitTimeout) {

		return new Builder(graphQlHandler, codecConfigurer, connectionInitTimeout);
	}


	@Override
	public List<String> getSubProtocols() {
		return SUB_PROTOCOL_LIST;
	}

	@Override
	public @Nullable CorsConfiguration getCorsConfiguration(ServerWebExchange exchange) {
		return this.corsConfiguration;
	}

	@SuppressWarnings("CallingSubscribeInNonBlockingScope")
	@Override
	public Mono<Void> handle(WebSocketSession session) {
		HandshakeInfo handshakeInfo = session.getHandshakeInfo();
		if ("graphql-ws".equalsIgnoreCase(handshakeInfo.getSubProtocol())) {
			if (logger.isDebugEnabled()) {
				logger.debug("apollographql/subscriptions-transport-ws is not supported, nor maintained. "
						+ "Please, use https://github.com/enisdenjo/graphql-ws.");
			}
			return session.close(GraphQlStatus.INVALID_MESSAGE_STATUS);
		}

		// Session state
		WebFluxSessionInfo sessionInfo = new WebFluxSessionInfo(session);
		AtomicReference<@Nullable  Map<String, Object>> connectionInitPayloadRef = new AtomicReference<>();
		AtomicBoolean connectionInitialized = new AtomicBoolean();
		Subscriptions subscriptions = new Subscriptions(this.maxSubscriptionsPerSession);

		Mono.delay(this.initTimeoutDuration)
				.then(Mono.defer(() ->
						connectionInitPayloadRef.compareAndSet(null, Collections.emptyMap()) ?
								session.close(GraphQlStatus.INIT_TIMEOUT_STATUS) :
								Mono.empty()))
				.subscribe();

		session.closeStatus()
				.doOnSuccess((closeStatus) -> {
					Map<String, Object> connectionInitPayload = connectionInitPayloadRef.get();
					if (connectionInitPayload == null) {
						return;
					}
					int statusCode = (closeStatus != null) ? closeStatus.getCode() : 1005;
					this.webSocketInterceptor.handleConnectionClosed(sessionInfo, statusCode, connectionInitPayload);
				})
				.subscribe();

		return session.send(session.receive().filter(this::isDataMessage).flatMap((webSocketMessage) -> {
			GraphQlWebSocketMessage message = this.codecDelegate.decode(webSocketMessage);
			if (message == null) {
				return GraphQlStatus.close(session, GraphQlStatus.INVALID_MESSAGE_STATUS);
			}
			String id = message.getId();
			Map<String, Object> payload = message.getPayload();
			switch (message.resolvedType()) {
				case SUBSCRIBE -> {
					if (!connectionInitialized.get()) {
						return GraphQlStatus.close(session, GraphQlStatus.UNAUTHORIZED_STATUS);
					}
					if (id == null) {
						return GraphQlStatus.close(session, GraphQlStatus.INVALID_MESSAGE_STATUS);
					}
					WebSocketGraphQlRequest request = new WebSocketGraphQlRequest(
							handshakeInfo.getUri(), handshakeInfo.getHeaders(), handshakeInfo.getCookies(),
							handshakeInfo.getRemoteAddress(), handshakeInfo.getAttributes(),
							payload, id, null, sessionInfo);
					if (logger.isDebugEnabled()) {
						logger.debug("Executing: " + request);
					}
					return this.graphQlHandler.handleRequest(request)
							.flatMapMany((response) -> handleResponse(session, id, subscriptions, response))
							.doOnTerminate(() -> subscriptions.remove(id));
				}
				case PING -> {
					return Flux.just(this.codecDelegate.encode(session, GraphQlWebSocketMessage.pong(null)));
				}
				case PONG -> {
					return Flux.empty();
				}
				case COMPLETE -> {
					if (id != null) {
						subscriptions.cancel(id);
						return this.webSocketInterceptor.handleCancelledSubscription(sessionInfo, id)
								.thenMany(Flux.empty());
					}
					return Flux.empty();
				}
				case CONNECTION_INIT -> {
					if (!connectionInitPayloadRef.compareAndSet(null, payload)) {
						return GraphQlStatus.close(session, GraphQlStatus.TOO_MANY_INIT_REQUESTS_STATUS);
					}
					Flux<WebSocketMessage> flux = this.webSocketInterceptor.handleConnectionInitialization(sessionInfo, payload)
							.defaultIfEmpty(Collections.emptyMap())
							.doOnNext((ackPayload) -> connectionInitialized.set(true))
							.map((ackPayload) -> this.codecDelegate.encodeConnectionAck(session, ackPayload))
							.flux();
					if (this.keepAliveDuration != null) {
						flux = flux.mergeWith(Flux.interval(this.keepAliveDuration, this.keepAliveDuration)
								.filter((aLong) -> !sessionInfo.checkMessagesSentAndClear())
								.map((aLong) -> this.codecDelegate.encode(session, GraphQlWebSocketMessage.ping(null))));
					}
					return flux.onErrorResume((ex) -> GraphQlStatus.close(session, GraphQlStatus.UNAUTHORIZED_STATUS));
				}
				default -> {
					return GraphQlStatus.close(session, GraphQlStatus.INVALID_MESSAGE_STATUS);
				}
			}
		}).doOnNext(sessionInfo::onMessageSent));
	}

	private boolean isDataMessage(WebSocketMessage message) {
		return (message.getType() != WebSocketMessage.Type.PING && message.getType() != WebSocketMessage.Type.PONG);
	}


	@SuppressWarnings("unchecked")
	private Flux<WebSocketMessage> handleResponse(WebSocketSession session, String id,
			Subscriptions subscriptions, WebGraphQlResponse response) {

		if (logger.isDebugEnabled()) {
			logger.debug("Execution result ready"
					+ (!CollectionUtils.isEmpty(response.getErrors()) ? " with errors: " + response.getErrors() : "")
					+ ".");
		}

		Flux<Map<String, Object>> responseFlux;
		if (response.getData() instanceof Publisher) {
			// Subscription
			responseFlux = Flux.from((Publisher<ExecutionResult>) response.getData())
					.map(ExecutionResult::toSpecification)
					.doOnSubscribe((subscription) -> subscriptions.add(id, subscription));
		}
		else {
			// Single response (query or mutation) that may contain errors
			responseFlux = Flux.just(response.toMap());
		}

		return responseFlux
				.map((responseMap) -> this.codecDelegate.encodeNext(session, id, responseMap))
				.concatWith(Mono.fromCallable(() -> this.codecDelegate.encodeComplete(session, id)))
				.doOnDiscard(WebSocketMessage.class, (msg) -> DataBufferUtils.release(msg.getPayload()))
				.onErrorResume((ex) -> {
					if (ex instanceof SubscriptionExistsException) {
						CloseStatus status = new CloseStatus(4409, "Subscriber for " + id + " already exists");
						return GraphQlStatus.close(session, status);
					}
					if (ex instanceof TooManySubscriptionsException) {
						if (logger.isErrorEnabled()) {
							logger.error("Subscriptions limit reached (" + this.maxSubscriptionsPerSession + ") for session '" + session.getId() + "'");
						}
						return GraphQlStatus.close(session, GraphQlStatus.UNAUTHORIZED_STATUS);
					}
					List<GraphQLError> errors;
					if (ex instanceof SubscriptionPublisherException subscriptionEx) {
						errors = subscriptionEx.getErrors();
					}
					else {
						if (logger.isErrorEnabled()) {
							logger.error("Unresolved " + ex.getClass().getSimpleName() + " for request id " + id, ex);
						}
						errors = Collections.singletonList(GraphqlErrorBuilder.newError()
								.message("Subscription error")
								.errorType(ErrorType.INTERNAL_ERROR)
								.build());
					}
					return Mono.fromCallable(() -> this.codecDelegate.encodeError(session, id, errors));
				});
	}


	private static final class GraphQlStatus {

		static final CloseStatus INVALID_MESSAGE_STATUS = new CloseStatus(4400, "Invalid message");

		static final CloseStatus UNAUTHORIZED_STATUS = new CloseStatus(4401, "Unauthorized");

		static final CloseStatus INIT_TIMEOUT_STATUS = new CloseStatus(4408, "Connection initialisation timeout");

		static final CloseStatus TOO_MANY_INIT_REQUESTS_STATUS = new CloseStatus(4429, "Too many initialisation requests");

		static <V> Flux<V> close(WebSocketSession session, CloseStatus status) {
			return session.close(status).thenMany(Mono.empty());
		}

	}


	private static final class WebFluxSessionInfo implements WebSocketSessionInfo {

		private final WebSocketSession session;

		private boolean messagesSent;

		private WebFluxSessionInfo(WebSocketSession session) {
			this.session = session;
		}

		@Override
		public String getId() {
			return this.session.getId();
		}

		@Override
		public Map<String, Object> getAttributes() {
			return this.session.getAttributes();
		}

		@Override
		public URI getUri() {
			return this.session.getHandshakeInfo().getUri();
		}

		@Override
		public HttpHeaders getHeaders() {
			return this.session.getHandshakeInfo().getHeaders();
		}

		@Override
		public Mono<Principal> getPrincipal() {
			return this.session.getHandshakeInfo().getPrincipal();
		}

		@Override
		public @Nullable InetSocketAddress getRemoteAddress() {
			return this.session.getHandshakeInfo().getRemoteAddress();
		}

		public void onMessageSent(WebSocketMessage message) {
			this.messagesSent = true;
		}

		public boolean checkMessagesSentAndClear() {
			boolean result = this.messagesSent;
			this.messagesSent = false;
			return result;
		}
	}


	@SuppressWarnings("serial")
	private static final class SubscriptionExistsException extends RuntimeException {
	}


	@SuppressWarnings("serial")
	private static final class TooManySubscriptionsException extends RuntimeException {
	}


	/**
	 * Tracks the active subscriptions for a session, enforcing the configured
	 * maximum number of concurrent subscriptions.
	 */
	private static final class Subscriptions {

		private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();

		private final int maxSubscriptionsPerSession;

		Subscriptions(int maxSubscriptionsPerSession) {
			this.maxSubscriptionsPerSession = maxSubscriptionsPerSession;
		}

		void add(String id, Subscription subscription) {
			synchronized (this.subscriptions) {
				if (this.maxSubscriptionsPerSession != -1 && this.subscriptions.size() >= this.maxSubscriptionsPerSession) {
					throw new TooManySubscriptionsException();
				}
				if (this.subscriptions.putIfAbsent(id, subscription) != null) {
					throw new SubscriptionExistsException();
				}
			}
		}

		void remove(String id) {
			this.subscriptions.remove(id);
		}

		void cancel(String id) {
			Subscription subscription = this.subscriptions.remove(id);
			if (subscription != null) {
				subscription.cancel();
			}
		}

	}


	/**
	 * Builder for {@link GraphQlWebSocketHandler}.
	 * @since 2.1.0
	 */
	public static final class Builder {

		private final WebGraphQlHandler graphQlHandler;

		private final CodecConfigurer codecConfigurer;

		private final Duration connectionInitTimeout;

		private @Nullable Duration keepAliveDuration;

		private @Nullable CorsConfiguration corsConfiguration = new CorsConfiguration();

		private int maxSubscriptionsPerSession = -1;

		private Builder(
				WebGraphQlHandler graphQlHandler, CodecConfigurer codecConfigurer, Duration connectionInitTimeout) {

			Assert.notNull(graphQlHandler, "WebGraphQlHandler is required");
			Assert.notNull(codecConfigurer, "CodecConfigurer is required");
			Assert.notNull(connectionInitTimeout, "'connectionInitTimeout' is required");

			this.graphQlHandler = graphQlHandler;
			this.codecConfigurer = codecConfigurer;
			this.connectionInitTimeout = connectionInitTimeout;
		}

		/**
		 * Configure how frequently to send ping messages when no other
		 * messages are being sent.
		 * <p>By default, this is not set, and keep-alive pings are not sent.
		 * @param keepAliveDuration the keep-alive duration to use
		 * @return this builder
		 */
		public Builder keepAliveDuration(@Nullable Duration keepAliveDuration) {
			this.keepAliveDuration = keepAliveDuration;
			return this;
		}

		/**
		 * Configure the CORS configuration to use for the handshake request.
		 * <p>By default, this is set to an empty {@link CorsConfiguration}.
		 * @param corsConfiguration the CORS configuration to use, or
		 * {@code null} to skip the CORS check
		 * @return this builder
		 */
		public Builder corsConfiguration(@Nullable CorsConfiguration corsConfiguration) {
			this.corsConfiguration = corsConfiguration;
			return this;
		}

		/**
		 * Configure the maximum number of concurrent subscriptions a single
		 * WebSocket session is allowed to have active at a given time.
		 * <p>By default, this is set to {@code -1}, meaning there is no limit.
		 * @param maxSubscriptionsPerSession the maximum number of concurrent
		 * subscriptions per session, or {@code -1} for no limit
		 * @return this builder
		 * @since 2.1.0
		 */
		public Builder maxSubscriptionsPerSession(int maxSubscriptionsPerSession) {
			Assert.isTrue(maxSubscriptionsPerSession == -1 || maxSubscriptionsPerSession > 0,
					"'maxSubscriptionsPerSession' must be positive, or -1 for no limit");
			this.maxSubscriptionsPerSession = maxSubscriptionsPerSession;
			return this;
		}

		/**
		 * Build the {@link GraphQlWebSocketHandler} instance.
		 */
		public GraphQlWebSocketHandler build() {
			return new GraphQlWebSocketHandler(
					this.graphQlHandler, this.codecConfigurer, this.connectionInitTimeout,
					this.keepAliveDuration, this.corsConfiguration, this.maxSubscriptionsPerSession);
		}

	}

}
