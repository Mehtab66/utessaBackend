package com.crm.crm_backend.shared.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A localhost-only HTTP CONNECT relay. Java's {@code HttpClient} drops the caller's {@code Authorization}
 * header when an {@code Authenticator} is set, so Availity cannot be called through an authenticated
 * proxy that way. This relay adds {@code Proxy-Authorization} on CONNECT and leaves the HTTPS request
 * untouched. It listens on 127.0.0.1 only.
 */
public final class AuthenticatedConnectProxy {

	private final ServerSocket server;
	private final ExecutorService pool;

	private AuthenticatedConnectProxy(ServerSocket server, ExecutorService pool) {
		this.server = server;
		this.pool = pool;
	}

	public static AuthenticatedConnectProxy start(String upstreamHost, int upstreamPort, String user, String password) throws IOException {
		ServerSocket server = new ServerSocket();
		server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
		ExecutorService pool = Executors.newCachedThreadPool(r -> {
			Thread t = new Thread(r, "availity-proxy");
			t.setDaemon(true);
			return t;
		});
		AuthenticatedConnectProxy proxy = new AuthenticatedConnectProxy(server, pool);
		String token = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
		Thread accept = new Thread(() -> proxy.accept(upstreamHost, upstreamPort, token), "availity-proxy-accept");
		accept.setDaemon(true);
		accept.start();
		return proxy;
	}

	public int port() {
		return server.getLocalPort();
	}

	private void accept(String upstreamHost, int upstreamPort, String token) {
		while (!server.isClosed()) {
			try {
				Socket client = server.accept();
				pool.execute(() -> handle(client, upstreamHost, upstreamPort, token));
			} catch (IOException ex) {
				if (server.isClosed()) {
					return;
				}
			}
		}
	}

	private static void handle(Socket client, String upstreamHost, int upstreamPort, String token) {
		Socket upstream = null;
		try {
			client.setSoTimeout(60_000);
			byte[] request = readHeaders(client.getInputStream());
			String first = firstLine(request);
			if (first == null || !first.regionMatches(true, 0, "CONNECT ", 0, 8)) {
				write(client, "HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n");
				return;
			}
			String target = first.substring(8).trim().split("\\s+", 2)[0];
			upstream = new Socket();
			upstream.connect(new InetSocketAddress(upstreamHost, upstreamPort), 15_000);
			upstream.setSoTimeout(60_000);
			write(upstream, "CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\nProxy-Authorization: Basic " + token + "\r\n\r\n");
			byte[] reply = readHeaders(upstream.getInputStream());
			String status = firstLine(reply);
			if (status == null || !status.contains(" 200")) {
				write(client, "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n");
				return;
			}
			write(client, "HTTP/1.1 200 Connection Established\r\n\r\n");
			byte[] leftover = leftover(reply);
			if (leftover.length > 0) {
				client.getOutputStream().write(leftover);
				client.getOutputStream().flush();
			}
			Socket up = upstream;
			Thread other = new Thread(() -> copy(client, up), "availity-proxy-copy");
			other.setDaemon(true);
			other.start();
			copy(up, client);
			other.join(1_000);
		} catch (Exception ignored) {
			// the caller sees a failed connection
		} finally {
			close(client);
			close(upstream);
		}
	}

	private static byte[] readHeaders(InputStream in) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int state = 0;
		while (state < 4) {
			int b = in.read();
			if (b < 0) {
				throw new IOException("closed");
			}
			out.write(b);
			state = switch (state) {
				case 0 -> b == '\r' ? 1 : 0;
				case 1 -> b == '\n' ? 2 : 0;
				case 2 -> b == '\r' ? 3 : 0;
				default -> b == '\n' ? 4 : 0;
			};
			if (out.size() > 16_384) {
				throw new IOException("headers too large");
			}
		}
		return out.toByteArray();
	}

	private static String firstLine(byte[] headers) {
		String text = new String(headers, StandardCharsets.ISO_8859_1);
		int end = text.indexOf("\r\n");
		return end < 0 ? null : text.substring(0, end);
	}

	private static byte[] leftover(byte[] headers) {
		for (int i = 0; i < headers.length - 3; i++) {
			if (headers[i] == '\r' && headers[i + 1] == '\n' && headers[i + 2] == '\r' && headers[i + 3] == '\n') {
				int start = i + 4;
				byte[] extra = new byte[headers.length - start];
				System.arraycopy(headers, start, extra, 0, extra.length);
				return extra;
			}
		}
		return new byte[0];
	}

	private static void copy(Socket from, Socket to) {
		byte[] buf = new byte[16_384];
		try {
			InputStream in = from.getInputStream();
			OutputStream out = to.getOutputStream();
			int n;
			while ((n = in.read(buf)) >= 0) {
				out.write(buf, 0, n);
				out.flush();
			}
		} catch (IOException ignored) {
			// the other side closed
		} finally {
			try {
				to.shutdownOutput();
			} catch (IOException ignored) {
			}
		}
	}

	private static void write(Socket socket, String text) throws IOException {
		socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
		socket.getOutputStream().flush();
	}

	private static void close(Socket socket) {
		if (socket != null) {
			try {
				socket.close();
			} catch (IOException ignored) {
			}
		}
	}
}
