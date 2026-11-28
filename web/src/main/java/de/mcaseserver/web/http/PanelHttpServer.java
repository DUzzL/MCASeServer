package de.mcaseserver.web.http;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpDecoderConfig;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.ScheduledFuture;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The panel's HTTP(S) server on Netty (the copy shipped with the Minecraft server; never bundled).
 *
 * <p>Event-loop threads only parse and write; handlers run on virtual threads, limited by a semaphore. Auto-read is
 * permanently off: requests decoded from one read are queued and answered strictly in order, and the next socket
 * read is only requested once all queued requests are answered, so responses never overtake each other. Limits: header size, body size, connection counts, a deadline for receiving a
 * complete request (slowloris), an idle timeout for keep-alive connections, and a TLS handshake timeout.
 */
// Netty write/close futures are handled through listeners or are fire-and-forget closes of misbehaving connections.
@SuppressWarnings("FutureReturnValueIgnored")
public final class PanelHttpServer implements AutoCloseable {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");

	private static final int MAX_INITIAL_LINE = 4096;
	private static final int MAX_HEADER_BYTES = 16 * 1024;
	/** 100 client header lines; the aggregator may add one (Content-Length) before the count is checked. */
	private static final int MAX_HEADER_COUNT = 101;
	private static final long REQUEST_DEADLINE_MS = 10_000;
	private static final long IDLE_TIMEOUT_MS = 30_000;
	/** Hard limit for handling one request incl. writing the response (above the 15 s password-hash wait). */
	private static final long PROCESSING_DEADLINE_MS = 60_000;
	private static final long HANDSHAKE_TIMEOUT_MS = 10_000;
	private static final long HANDLER_PERMIT_WAIT_MS = 2_000;

	private final HttpSettings settings;
	private final Dispatcher dispatcher;
	private final AtomicReference<SslContext> sslContext;
	private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
	private final Semaphore handlerPermits;
	private final AtomicInteger connections = new AtomicInteger();
	/** Large bodies (selection uploads) received or waiting for their handler at the same time. */
	private final Semaphore largeBodies = new Semaphore(2);
	/** Peers currently holding a large-body slot (at most one each, except trusted proxies). */
	private final java.util.Set<InetAddress> largeBodyPeers = ConcurrentHashMap.newKeySet();
	private final ConcurrentHashMap<InetAddress, AtomicInteger> perIp = new ConcurrentHashMap<>();
	private EventLoopGroup boss;
	private EventLoopGroup workers;
	private Channel serverChannel;

	/**
	 * @param ssl supplier of the current TLS context, or {@code null} for plain HTTP; the supplier is queried for every
	 *            new connection, so certificate reloads take effect without restart
	 */
	public PanelHttpServer(HttpSettings settings, Dispatcher dispatcher, Supplier<SslContext> ssl) {
		this.settings = settings;
		this.dispatcher = dispatcher;
		this.sslContext = new AtomicReference<>(ssl == null ? null : ssl.get());
		this.handlerPermits = new Semaphore(settings.maxConcurrentRequests());
	}

	/** Replaces the TLS context for new connections (certificate renewal). */
	public void updateSslContext(SslContext context) {
		if (sslContext.get() == null) {
			throw new IllegalStateException("server was started without TLS");
		}
		sslContext.set(context);
	}

	public synchronized InetSocketAddress start() throws InterruptedException {
		boss = new MultiThreadIoEventLoopGroup(1, new DefaultThreadFactory("mcase-http-boss", true),
				NioIoHandler.newFactory());
		workers = new MultiThreadIoEventLoopGroup(settings.workerThreads(),
				new DefaultThreadFactory("mcase-http-worker", true), NioIoHandler.newFactory());
		ServerBootstrap bootstrap = new ServerBootstrap()
				.group(boss, workers)
				.channel(NioServerSocketChannel.class)
				.option(ChannelOption.SO_BACKLOG, 128)
				.childOption(ChannelOption.TCP_NODELAY, true)
				.childOption(ChannelOption.AUTO_READ, false)
				.childHandler(new Initializer());
		InetAddress bind = IpLiterals.parse(settings.bindAddress());
		if (bind == null) {
			throw new IllegalArgumentException("bindAddress is not an IP literal");
		}
		serverChannel = bootstrap.bind(new InetSocketAddress(bind, settings.port())).sync().channel();
		return (InetSocketAddress) serverChannel.localAddress();
	}

	@Override
	public synchronized void close() {
		if (serverChannel != null) {
			serverChannel.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
			serverChannel = null;
		}
		if (workers != null) {
			workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(5, TimeUnit.SECONDS);
			boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(5, TimeUnit.SECONDS);
			workers = null;
			boss = null;
		}
		handlers.shutdownNow();
	}

	public int openConnections() {
		return connections.get();
	}

	private final class Initializer extends ChannelInitializer<SocketChannel> {
		@Override
		protected void initChannel(SocketChannel channel) {
			ChannelPipeline pipeline = channel.pipeline();
			pipeline.addLast("limit", new ConnectionLimiter());
			SslContext ssl = sslContext.get();
			if (ssl != null) {
				SslHandler handler = ssl.newHandler(channel.alloc());
				handler.setHandshakeTimeoutMillis(HANDSHAKE_TIMEOUT_MS);
				pipeline.addLast("tls", handler);
			}
			pipeline.addLast("deadline", new RequestDeadline());
			pipeline.addLast("codec", new HttpServerCodec(new HttpDecoderConfig()
					.setMaxInitialLineLength(MAX_INITIAL_LINE)
					.setMaxHeaderSize(MAX_HEADER_BYTES)
					.setMaxChunkSize(8192)));
			pipeline.addLast("chunked", new io.netty.handler.stream.ChunkedWriteHandler());
			pipeline.addLast("bodyLimit", new BodyLimit());
			pipeline.addLast("aggregate", new HttpObjectAggregator(settings.maxLargeBodyBytes(), true) {
				@Override
				protected void handleOversizedMessage(ChannelHandlerContext ctx, io.netty.handler.codec.http.HttpMessage oversized) {
					writeAndClose(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
				}
			});
			pipeline.addLast("handler", new RequestHandler(ssl != null));
		}
	}

	/**
	 * Applies the body limit of each request: the small JSON limit, or the large limit for the configured upload
	 * paths. A large body holds one of two global slots until its connection has answered all queued requests, which
	 * bounds the memory that unauthenticated clients can occupy.
	 */
	private final class BodyLimit extends ChannelInboundHandlerAdapter {
		private long limit;
		private long received;
		private boolean holdsSlot;
		private InetAddress slotPeer;
		private boolean rejected;

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
			if (msg instanceof io.netty.handler.codec.http.HttpRequest request) {
				rejected = false;
				received = 0;
				String uri = request.uri();
				int query = uri.indexOf('?');
				String path = query < 0 ? uri : uri.substring(0, query);
				boolean large = request.method().equals(io.netty.handler.codec.http.HttpMethod.POST)
						&& settings.largeBodyPaths().contains(path);
				limit = settings.maxJsonBodyBytes();
				if (large) {
					// Only a live session may occupy one of the few large-body slots, so anonymous clients cannot block
					// uploads for operators; one slot per client address unless it is a trusted proxy.
					if (!dispatcher.hasLiveSessionCookie(request.headers().getAll(HttpHeaderNames.COOKIE))) {
						reject(ctx, msg, HttpResponseStatus.UNAUTHORIZED);
						return;
					}
					InetAddress peer = ((InetSocketAddress) ctx.channel().remoteAddress()).getAddress();
					boolean perPeer = !peer.isLoopbackAddress()
							&& settings.trustedProxies().stream().noneMatch(cidr -> cidr.contains(peer));
					if (holdsSlot || (perPeer && !largeBodyPeers.add(peer))) {
						reject(ctx, msg, HttpResponseStatus.SERVICE_UNAVAILABLE);
						return;
					}
					if (!largeBodies.tryAcquire()) {
						if (perPeer) {
							largeBodyPeers.remove(peer);
						}
						reject(ctx, msg, HttpResponseStatus.SERVICE_UNAVAILABLE);
						return;
					}
					holdsSlot = true;
					slotPeer = perPeer ? peer : null;
					limit = settings.maxLargeBodyBytes();
				}
				if (HttpUtil.getContentLength(request, -1L) > limit) {
					reject(ctx, msg, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
					return;
				}
			} else if (msg instanceof io.netty.handler.codec.http.HttpContent content) {
				if (rejected) {
					content.release();
					return;
				}
				received += content.content().readableBytes();
				if (received > limit) {
					reject(ctx, msg, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
					return;
				}
			}
			super.channelRead(ctx, msg);
		}

		private void reject(ChannelHandlerContext ctx, Object msg, HttpResponseStatus status) {
			io.netty.util.ReferenceCountUtil.release(msg);
			rejected = true;
			writeAndClose(ctx, status);
		}

		@Override
		public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
			if (evt == RequestEvent.COMPLETED) {
				releaseSlot();
			}
			super.userEventTriggered(ctx, evt);
		}

		@Override
		public void channelInactive(ChannelHandlerContext ctx) throws Exception {
			releaseSlot();
			super.channelInactive(ctx);
		}

		private void releaseSlot() {
			if (holdsSlot) {
				holdsSlot = false;
				largeBodies.release();
				if (slotPeer != null) {
					largeBodyPeers.remove(slotPeer);
					slotPeer = null;
				}
			}
		}
	}

	/** IPv6 clients are counted per /64 (one customer usually owns a whole /64). */
	static InetAddress limitKey(InetAddress address) {
		if (address instanceof java.net.Inet6Address) {
			byte[] bytes = address.getAddress();
			java.util.Arrays.fill(bytes, 8, 16, (byte) 0);
			try {
				return InetAddress.getByAddress(bytes);
			} catch (java.net.UnknownHostException e) {
				return address;
			}
		}
		return address;
	}

	/** Enforces global and per-IP connection limits at accept time. */
	private final class ConnectionLimiter extends ChannelInboundHandlerAdapter {
		private InetAddress address;

		@Override
		public void channelActive(ChannelHandlerContext ctx) throws Exception {
			address = limitKey(((InetSocketAddress) ctx.channel().remoteAddress()).getAddress());
			int total = connections.incrementAndGet();
			int own = perIp.computeIfAbsent(address, a -> new AtomicInteger()).incrementAndGet();
			if (total > settings.maxConnections() || own > settings.maxConnectionsPerIp()) {
				LOGGER.debug("MCASeServer: connection limit reached, rejecting {}", address.getHostAddress());
				ctx.close();
				return;
			}
			super.channelActive(ctx);
			// Auto-read is off; request the first request explicitly. The read must start at the pipeline tail so that it
			// passes the flow-control handler, which only releases a decoded message when asked to.
			ctx.channel().read();
		}

		@Override
		public void channelInactive(ChannelHandlerContext ctx) throws Exception {
			if (address != null) {
				connections.decrementAndGet();
				perIp.computeIfPresent(address, (a, count) -> count.decrementAndGet() <= 0 ? null : count);
			}
			super.channelInactive(ctx);
		}

		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			// Connection-level errors (resets, TLS failures) are routine for an internet-facing port.
			ctx.close();
		}
	}

	/**
	 * Connection deadlines: idle between requests {@link #IDLE_TIMEOUT_MS}; once the first byte of a request arrives,
	 * the complete request within {@link #REQUEST_DEADLINE_MS} (slowloris); handling plus writing the response within
	 * {@link #PROCESSING_DEADLINE_MS} (stuck handlers, clients that never read). Expiry closes the connection.
	 */
	private static final class RequestDeadline extends ChannelInboundHandlerAdapter {
		private ScheduledFuture<?> timer;
		private boolean receiving;
		private boolean processing;

		@Override
		public void channelActive(ChannelHandlerContext ctx) throws Exception {
			arm(ctx, IDLE_TIMEOUT_MS);
			super.channelActive(ctx);
		}

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
			if (!receiving && !processing) {
				receiving = true;
				arm(ctx, REQUEST_DEADLINE_MS);
			}
			super.channelRead(ctx, msg);
		}

		@Override
		public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
			if (evt == RequestEvent.RECEIVED) {
				receiving = false;
				processing = true;
				arm(ctx, PROCESSING_DEADLINE_MS);
			} else if (evt == RequestEvent.PROGRESS && processing) {
				// A streamed response that keeps moving is not stuck.
				arm(ctx, PROCESSING_DEADLINE_MS);
			} else if (evt == RequestEvent.COMPLETED) {
				processing = false;
				arm(ctx, IDLE_TIMEOUT_MS);
			}
			// Later handlers (body limit) track the same request events.
			super.userEventTriggered(ctx, evt);
		}

		@Override
		public void channelInactive(ChannelHandlerContext ctx) throws Exception {
			cancel();
			super.channelInactive(ctx);
		}

		private void arm(ChannelHandlerContext ctx, long millis) {
			cancel();
			timer = ctx.executor().schedule(() -> {
				ctx.close();
			}, millis, TimeUnit.MILLISECONDS);
		}

		private void cancel() {
			if (timer != null) {
				timer.cancel(false);
				timer = null;
			}
		}
	}

	private enum RequestEvent {
		RECEIVED, PROGRESS, COMPLETED
	}

	/**
	 * Handles one request at a time per connection. Requests that arrive while one is being handled (pipelining, or
	 * several requests decoded from one read) are queued and answered strictly in order; the next socket read is only
	 * requested once the queue is empty.
	 */
	private final class RequestHandler extends ChannelInboundHandlerAdapter {
		private static final int MAX_QUEUED = 8;
		/** Bodies waiting in the queue of one connection (pipelining) may not hold more than this. */
		private static final int MAX_QUEUED_BYTES = 1 << 20;

		private final boolean tls;
		private final java.util.ArrayDeque<Pending> queue = new java.util.ArrayDeque<>();
		private boolean inFlight;

		RequestHandler(boolean tls) {
			this.tls = tls;
		}

		private record Pending(Request request, boolean keepAlive, HttpResponseStatus rejectWith) {
		}

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			if (!(msg instanceof FullHttpRequest message)) {
				io.netty.util.ReferenceCountUtil.release(msg);
				return;
			}
			Pending pending;
			try {
				pending = toPending(ctx, message);
			} finally {
				message.release();
			}
			long queuedBytes = 0;
			for (Pending queued : queue) {
				queuedBytes += queued.request() == null ? 0 : queued.request().body().length;
			}
			if (queue.size() >= MAX_QUEUED || (inFlight && pending.request() != null
					&& queuedBytes + pending.request().body().length > MAX_QUEUED_BYTES)) {
				ctx.close();
				return;
			}
			queue.addLast(pending);
			if (!inFlight) {
				next(ctx);
			}
		}

		private Pending toPending(ChannelHandlerContext ctx, FullHttpRequest message) {
			if (message.decoderResult().isFailure() || message.headers().size() > MAX_HEADER_COUNT
					|| (message.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)
							&& message.headers().contains(HttpHeaderNames.CONTENT_LENGTH))) {
				// Malformed, too many headers, or ambiguous framing (request smuggling vector).
				return new Pending(null, false, HttpResponseStatus.BAD_REQUEST);
			}
			return new Pending(toRequest(ctx, message), HttpUtil.isKeepAlive(message), null);
		}

		/** Starts the next queued request, or asks for more input when idle. Runs on the event loop. */
		private void next(ChannelHandlerContext ctx) {
			Pending pending = queue.pollFirst();
			if (pending == null) {
				inFlight = false;
				ctx.pipeline().fireUserEventTriggered(RequestEvent.COMPLETED);
				ctx.channel().read();
				return;
			}
			inFlight = true;
			ctx.pipeline().fireUserEventTriggered(RequestEvent.RECEIVED);
			if (pending.rejectWith() != null) {
				queue.clear();
				writeAndClose(ctx, pending.rejectWith());
				return;
			}
			Request request = pending.request();
			// The permit is taken on the virtual thread: the event loop must never block.
			handlers.execute(() -> {
				Response response;
				boolean acquired;
				try {
					acquired = handlerPermits.tryAcquire(HANDLER_PERMIT_WAIT_MS, TimeUnit.MILLISECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					acquired = false;
				}
				if (!acquired) {
					Response busy = Response.error(503, "busy").closeConnection();
					ctx.executor().execute(() -> {
						queue.clear();
						write(ctx, busy, false, null);
					});
					return;
				}
				try {
					response = dispatcher.dispatch(request);
					if ("HEAD".equals(request.method())) {
						response = headOf(response);
					}
				} catch (Throwable t) {
					// Errors escaping the dispatcher must still answer and free the connection.
					LOGGER.error("MCASeServer: request handling failed", t);
					response = Response.error(500, "internal_error").closeConnection();
				} finally {
					handlerPermits.release();
				}
				Response out = response;
				ctx.executor().execute(() -> write(ctx, out, pending.keepAlive(), () -> next(ctx)));
			});
		}

		private Request toRequest(ChannelHandlerContext ctx, FullHttpRequest message) {
			Map<String, List<String>> headers = new HashMap<>();
			for (Map.Entry<String, String> header : message.headers()) {
				headers.computeIfAbsent(header.getKey().toLowerCase(Locale.ROOT), k -> new java.util.ArrayList<>())
						.add(header.getValue());
			}
			String uri = message.uri();
			int query = uri.indexOf('?');
			String path = query >= 0 ? uri.substring(0, query) : uri;
			String rawQuery = query >= 0 ? uri.substring(query + 1) : "";
			ByteBuf content = message.content();
			byte[] body = new byte[content.readableBytes()];
			content.readBytes(body);
			InetAddress peer = ((InetSocketAddress) ctx.channel().remoteAddress()).getAddress();
			return new Request(message.method().name(), path, rawQuery, headers, body, peer, tls);
		}

		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			ctx.close();
		}
	}

	/** Streams a file body; the processing deadline is re-armed while data keeps flowing. */
	private static void writeFile(ChannelHandlerContext ctx, Response response, boolean keepAlive, Runnable onDone) {
		java.io.RandomAccessFile file;
		long length;
		try {
			file = new java.io.RandomAccessFile(response.file().toFile(), "r");
			length = file.length();
		} catch (java.io.IOException e) {
			write(ctx, Response.error(404, "not_found"), keepAlive, onDone);
			return;
		}
		io.netty.handler.codec.http.HttpResponse head = new io.netty.handler.codec.http.DefaultHttpResponse(
				HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(response.status()));
		response.headers().forEach((name, value) -> head.headers().set(name, value));
		if (response.contentType() != null) {
			head.headers().set(HttpHeaderNames.CONTENT_TYPE, response.contentType());
		}
		boolean close = !keepAlive || response.close();
		head.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
		head.headers().set(HttpHeaderNames.CONNECTION, close ? HttpHeaderValues.CLOSE : HttpHeaderValues.KEEP_ALIVE);
		ctx.write(head);
		io.netty.channel.ChannelProgressivePromise promise = ctx.newProgressivePromise();
		promise.addListener(new io.netty.channel.ChannelProgressiveFutureListener() {
			@Override
			public void operationProgressed(io.netty.channel.ChannelProgressiveFuture future, long progress, long total) {
				ctx.pipeline().fireUserEventTriggered(RequestEvent.PROGRESS);
			}

			@Override
			public void operationComplete(io.netty.channel.ChannelProgressiveFuture future) {
				if (close || !future.isSuccess()) {
					future.channel().close();
					return;
				}
				if (onDone != null) {
					onDone.run();
				}
			}
		});
		try {
			ctx.writeAndFlush(new io.netty.handler.codec.http.HttpChunkedInput(
					new io.netty.handler.stream.ChunkedFile(file, 0, length, 64 * 1024)), promise);
		} catch (java.io.IOException e) {
			ctx.close();
		}
	}

	private static Response headOf(Response response) {
		Response head = new Response(response.status(), response.contentType(), new byte[0]);
		response.headers().forEach(head::header);
		return head;
	}

	/** Transport-level error (before the dispatcher): still carries the base security headers. */
	private static void writeAndClose(ChannelHandlerContext ctx, HttpResponseStatus status) {
		write(ctx, Response.error(status.code(), status.reasonPhrase().toLowerCase(Locale.ROOT).replace(' ', '_'))
				.closeConnection(), false, null);
	}

	/**
	 * Writes a response; on success of a keep-alive response runs {@code onDone} (next queued request).
	 */
	private static void write(ChannelHandlerContext ctx, Response response, boolean keepAlive, Runnable onDone) {
		Dispatcher.addBaseSecurityHeaders(response);
		if (response.file() != null) {
			writeFile(ctx, response, keepAlive, onDone);
			return;
		}
		FullHttpResponse out = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
				HttpResponseStatus.valueOf(response.status()), Unpooled.wrappedBuffer(response.body()));
		response.headers().forEach((name, value) -> out.headers().set(name, value));
		if (response.contentType() != null) {
			out.headers().set(HttpHeaderNames.CONTENT_TYPE, response.contentType());
		}
		boolean close = !keepAlive || response.close();
		out.headers().set(HttpHeaderNames.CONTENT_LENGTH, response.body().length);
		out.headers().set(HttpHeaderNames.CONNECTION, close ? HttpHeaderValues.CLOSE : HttpHeaderValues.KEEP_ALIVE);
		ctx.writeAndFlush(out).addListener((ChannelFutureListener) future -> {
			if (close || !future.isSuccess()) {
				future.channel().close();
				return;
			}
			if (onDone != null) {
				onDone.run();
			}
		});
	}
}
