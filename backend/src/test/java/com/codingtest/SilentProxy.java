package com.codingtest;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DB 앞에 두는 TCP 중계기. silenceCurrentConnections() 를 부르면 그때까지 맺은 연결은 끊지 않은 채 아무것도 전달하지 않는다.
 * 새 연결은 정상으로 전달한다. DB 가 말없이 다른 서버로 옮겨 간 상황(RDS Multi-AZ 장애 전환)과 같다.
 */
class SilentProxy implements AutoCloseable {

	private final ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
	private final AtomicInteger generation = new AtomicInteger();
	private final String targetHost;
	private final int targetPort;

	SilentProxy(String targetHost, int targetPort) throws IOException {
		this.targetHost = targetHost;
		this.targetPort = targetPort;
		Thread.startVirtualThread(this::acceptConnections);
	}

	int port() {
		return serverSocket.getLocalPort();
	}

	void silenceCurrentConnections() {
		generation.incrementAndGet();
	}

	private void acceptConnections() {
		try {
			while (true) {
				Socket client = serverSocket.accept();
				Socket target = new Socket(targetHost, targetPort);
				int connectedGeneration = generation.get();
				Thread.startVirtualThread(() -> forward(client, target, connectedGeneration));
				Thread.startVirtualThread(() -> forward(target, client, connectedGeneration));
			}
		} catch (IOException closed) {
			// close() 로 끝난다
		}
	}

	private void forward(Socket from, Socket to, int connectedGeneration) {
		byte[] buffer = new byte[8192];
		try {
			InputStream input = from.getInputStream();
			OutputStream output = to.getOutputStream();
			for (int length = input.read(buffer); length >= 0; length = input.read(buffer)) {
				if (generation.get() == connectedGeneration) {
					output.write(buffer, 0, length);
				}
			}
			if (generation.get() == connectedGeneration) {
				to.close();
			}
		} catch (IOException disconnected) {
			// 한쪽이 연결을 닫았다
		}
	}

	@Override
	public void close() throws IOException {
		serverSocket.close();
	}

}
