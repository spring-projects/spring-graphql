/*
 * Copyright and licensing information for this source code can be found in
 * the NOTICE and LICENSE files distributed with this project.
 */

package org.springframework.graphql.server.webmvc;


import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import graphql.schema.DataFetcher;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;

import org.springframework.graphql.BookSource;
import org.springframework.graphql.GraphQlSetup;
import org.springframework.graphql.server.WebGraphQlHandler;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.function.AsyncServerResponse;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

/**
 * Tests for {@link GraphQlSseHandler}.
 *
 * @author Brian Clozel
 */
@SuppressWarnings("ReactiveStreamsUnusedPublisher")
class GraphQlSseHandlerTests {

	private static final List<HttpMessageConverter<?>> MESSAGE_READERS =
			List.of(new JacksonJsonHttpMessageConverter());

	private static final AtomicBoolean DATA_FETCHER_CANCELLED = new AtomicBoolean();

	private static final DataFetcher<?> SEARCH_DATA_FETCHER = env -> {
		String author = env.getArgument("author");
		return Flux.fromIterable(BookSource.books())
				.filter((book) -> book.getAuthor().getFullName().contains(author))
				.doOnCancel(() -> DATA_FETCHER_CANCELLED.set(true));
	};

	private static final String BOOK_SEARCH_REQUEST = """
			{ "query": "subscription TestSubscription { bookSearch(author:\\"Orwell\\") { id name } }" }
			""";


	@Test
	void shouldRejectQueryOperations() throws Exception {
		GraphQlSseHandler handler = createSseHandler(SEARCH_DATA_FETCHER);
		MockHttpServletRequest request = createServletRequest("{ \"query\": \"{ bookById(id: 42) {name} }\"}");
		MockHttpServletResponse response = handleAndAwait(request, handler);

		assertThat(response.getContentType()).isEqualTo(MediaType.TEXT_EVENT_STREAM_VALUE);
		assertThat(response.getContentAsString()).isEqualTo("""
				event:next
				data: {"errors":[{"message":"Operation type 'QUERY' is not allowed for this request","extensions":{"classification":"OperationNotSupported"}}]}

				event:complete
				data:\s

				""");
	}

	@Test
	void shouldWriteMultipleEventsForSubscription() throws Exception {
		GraphQlSseHandler handler = createSseHandler(SEARCH_DATA_FETCHER);
		MockHttpServletRequest request = createServletRequest(BOOK_SEARCH_REQUEST);
		MockHttpServletResponse response = handleAndAwait(request, handler);

		assertThat(response.getContentType()).isEqualTo(MediaType.TEXT_EVENT_STREAM_VALUE);
		assertThat(response.getContentAsString()).isEqualTo("""
				event:next
				data: {"data":{"bookSearch":{"id":"1","name":"Nineteen Eighty-Four"}}}

				event:next
				data: {"data":{"bookSearch":{"id":"5","name":"Animal Farm"}}}

				event:complete
				data:\s

				""");
	}

	@Test // gh-1213
	void shouldHandleNonPublisherValue() throws Exception {
		GraphQlSseHandler handler = createSseHandler(env -> BookSource.getBook(1L));
		MockHttpServletRequest request = createServletRequest("""
				{ "query": "subscription TestSubscription { bookSearch { id name } }" }
				""");
		MockHttpServletResponse response = handleAndAwait(request, handler);

		assertThat(response.getContentType()).isEqualTo(MediaType.TEXT_EVENT_STREAM_VALUE);
		assertThat(response.getContentAsString()).isEqualTo("""
				event:next
				data: {"data":{"bookSearch":{"id":"1","name":"Nineteen Eighty-Four"}}}

				event:complete
				data:\s

				""");
	}

	@Test
	void shouldSendKeepAlivePings() throws Exception {
		WebGraphQlHandler webGraphQlHandler = createWebGraphQlHandler(env -> Mono.delay(Duration.ofMillis(50)).then());
		GraphQlSseHandler handler = GraphQlSseHandler.builder(webGraphQlHandler).keepAliveDuration(Duration.ofMillis(10)).build();

		MockHttpServletRequest request = createServletRequest(BOOK_SEARCH_REQUEST);
		MockHttpServletResponse response = handleRequest(request, handler);
		await().atMost(Duration.ofSeconds(1)).until(() -> response.getContentAsString().contains("complete"));

		assertThat(response.getContentAsString())
				.startsWith("""
					:

					:

					""")
				.endsWith("""
					:

					event:complete
					data:\s

					""");
	}

	@Test
	void shouldWriteEventsAndTerminalError() throws Exception {

		DataFetcher<?> errorDataFetcher = env -> Flux.just(BookSource.getBook(1L))
				.concatWith(Flux.error(new IllegalStateException("test error")));

		GraphQlSseHandler handler = createSseHandler(errorDataFetcher);
		MockHttpServletRequest request = createServletRequest(BOOK_SEARCH_REQUEST);
		MockHttpServletResponse response = handleAndAwait(request, handler);

		assertThat(response.getContentType()).isEqualTo(MediaType.TEXT_EVENT_STREAM_VALUE);
		assertThat(response.getContentAsString()).isEqualTo("""
				event:next
				data: {"data":{"bookSearch":{"id":"1","name":"Nineteen Eighty-Four"}}}

				event:next
				data: {"errors":[{"message":"Subscription error","locations":[],"extensions":{"classification":"INTERNAL_ERROR"}}]}

				event:complete
				data:\s

				""");
	}

	@Test
	void shouldCancelDataFetcherPublisherWhenWritingFails() throws Exception {
		GraphQlSseHandler handler = createSseHandler(SEARCH_DATA_FETCHER);
		MockHttpServletRequest servletRequest = createServletRequest(BOOK_SEARCH_REQUEST);
		HttpServletResponse servletResponse = mock(HttpServletResponse.class);
		ServletOutputStream outputStream = mock(ServletOutputStream.class);

		willThrow(new IOException("broken pipe")).given(outputStream).write(any(byte[].class), anyInt(), anyInt());
		given(servletResponse.getOutputStream()).willReturn(outputStream);

		ServerRequest request = ServerRequest.create(servletRequest, MESSAGE_READERS);
		ServerResponse response = handler.handleRequest(request);
		if (response instanceof AsyncServerResponse asyncResponse) {
			asyncResponse.block();
		}

		response.writeTo(servletRequest, servletResponse, new DefaultContext());
		await().atMost(Duration.ofMillis(500)).until(DATA_FETCHER_CANCELLED::get);
	}

	@Test
	void shouldEndQuietlyWhenWritingCompleteEventFails() throws Exception {
		GraphQlSseHandler handler = createSseHandler((env) -> Flux.empty());
		MockHttpServletRequest servletRequest = createServletRequest(BOOK_SEARCH_REQUEST);
		HttpServletResponse servletResponse = mock(HttpServletResponse.class);
		ServletOutputStream outputStream = mock(ServletOutputStream.class);

		willThrow(new IOException("broken pipe")).given(outputStream).write(any(byte[].class), anyInt(), anyInt());
		given(servletResponse.getOutputStream()).willReturn(outputStream);

		ServerRequest request = ServerRequest.create(servletRequest, MESSAGE_READERS);
		ServerResponse response = handler.handleRequest(request);
		if (response instanceof AsyncServerResponse asyncResponse) {
			asyncResponse.block();
		}

		response.writeTo(servletRequest, servletResponse, new DefaultContext());

		// Only the failed "complete" event: no error event or second "complete" for a client that has gone
		then(outputStream).should(times(1)).write(any(byte[].class), anyInt(), anyInt());
	}

	@Test
	void shouldEndQuietlyWhenWritingTerminalErrorFails() throws Exception {
		GraphQlSseHandler handler = createSseHandler((env) -> Flux.error(new IllegalStateException("test error")));
		MockHttpServletRequest servletRequest = createServletRequest(BOOK_SEARCH_REQUEST);
		HttpServletResponse servletResponse = mock(HttpServletResponse.class);
		ServletOutputStream outputStream = mock(ServletOutputStream.class);

		willThrow(new IOException("broken pipe")).given(outputStream).write(any(byte[].class), anyInt(), anyInt());
		given(servletResponse.getOutputStream()).willReturn(outputStream);

		ServerRequest request = ServerRequest.create(servletRequest, MESSAGE_READERS);
		ServerResponse response = handler.handleRequest(request);
		if (response instanceof AsyncServerResponse asyncResponse) {
			asyncResponse.block();
		}

		List<Throwable> droppedErrors = new CopyOnWriteArrayList<>();
		Hooks.onErrorDropped(droppedErrors::add);
		try {
			response.writeTo(servletRequest, servletResponse, new DefaultContext());
		}
		finally {
			Hooks.resetOnErrorDropped();
		}

		assertThat(droppedErrors).isEmpty();
	}

	@Test
	void shouldCancelDataFetcherWhenAsyncTimeout() throws Exception {
		DataFetcher<?> errorDataFetcher = env -> Flux.just(BookSource.getBook(1L))
				.delayElements(Duration.ofMillis(500)).doOnCancel(() -> DATA_FETCHER_CANCELLED.set(true));

		GraphQlSseHandler handler = createSseHandler(errorDataFetcher);
		MockHttpServletRequest servletRequest = createServletRequest(BOOK_SEARCH_REQUEST);

		MockHttpServletResponse servletResponse = handleRequest(servletRequest, handler);
		for (AsyncListener listener : ((MockAsyncContext) servletRequest.getAsyncContext()).getListeners()) {
			listener.onTimeout(new AsyncEvent(servletRequest.getAsyncContext()));
		}

		assertThat(DATA_FETCHER_CANCELLED.get()).isTrue();
		assertThat(servletResponse.getContentType()).isEqualTo(MediaType.TEXT_EVENT_STREAM_VALUE);
		assertThat(servletResponse.getContentAsString()).isEmpty();
	}

	@Test
	void shouldRejectUnsupportedHttpMethod() {
		WebGraphQlHandler webGraphQlHandler = createWebGraphQlHandler(SEARCH_DATA_FETCHER);

		assertThatIllegalArgumentException()
				.isThrownBy(() -> GraphQlSseHandler.builder(webGraphQlHandler).httpMethods(HttpMethod.DELETE).build())
				.withMessageContaining("must be a subset of");
	}

	private GraphQlSseHandler createSseHandler(DataFetcher<?> dataFetcher) {
		return GraphQlSseHandler.builder(createWebGraphQlHandler(dataFetcher)).build();
	}

	private static WebGraphQlHandler createWebGraphQlHandler(DataFetcher<?> dataFetcher) {
		return GraphQlSetup.schemaResource(BookSource.schema)
				.queryFetcher("bookById", (env) -> BookSource.getBookWithoutAuthor(1L))
				.subscriptionFetcher("bookSearch", dataFetcher)
				.toWebGraphQlHandler();
	}

	private MockHttpServletRequest createServletRequest(String query) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/");
		request.setContentType(MediaType.APPLICATION_JSON_VALUE);
		request.setContent(query.getBytes(StandardCharsets.UTF_8));
		request.addHeader("Accept", MediaType.TEXT_EVENT_STREAM_VALUE);
		request.setAsyncSupported(true);
		return request;
	}

	private MockHttpServletResponse handleRequest(
			MockHttpServletRequest servletRequest, GraphQlSseHandler handler) throws ServletException, IOException {
		ServerRequest request = ServerRequest.create(servletRequest, MESSAGE_READERS);
		ServerResponse response = handler.handleRequest(request);
		if (response instanceof AsyncServerResponse asyncResponse) {
			asyncResponse.block();
		}
		MockHttpServletResponse servletResponse = new MockHttpServletResponse();
		response.writeTo(servletRequest, servletResponse, new DefaultContext());
		return servletResponse;
	}

	private MockHttpServletResponse handleAndAwait(
			MockHttpServletRequest servletRequest, GraphQlSseHandler handler) throws ServletException, IOException {
		MockHttpServletResponse servletResponse = handleRequest(servletRequest, handler);
		await().atMost(Duration.ofMillis(500)).until(() -> servletResponse.getContentAsString().contains("complete"));
		return servletResponse;
	}


	private static class DefaultContext implements ServerResponse.Context {

		@Override
		public List<HttpMessageConverter<?>> messageConverters() {
			return MESSAGE_READERS;
		}

	}

}
