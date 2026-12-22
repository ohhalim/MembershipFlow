package com.membershipflow.watchlist.support;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

public class FakeSmtpServer implements AutoCloseable {

    public static final String DROP_AFTER_ACCEPT = "DROP_AFTER_ACCEPT";

    @FunctionalInterface
    public interface Policy {
        String replyFor(String recipient, int attempt);
    }

    private static final int BACKLOG = 1024;

    private final ServerSocket serverSocket;
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> delivered = new ConcurrentHashMap<>();
    private final AtomicInteger acceptedCount = new AtomicInteger();
    private final AtomicInteger openConnections = new AtomicInteger();
    private final AtomicInteger maxConnections = new AtomicInteger();
    private final List<String> messages = new CopyOnWriteArrayList<>();

    private volatile Duration delay = Duration.ZERO;
    private volatile Policy recipientPolicy = (recipient, attempt) -> null;
    private volatile Policy dataPolicy = (recipient, attempt) -> null;
    private volatile boolean keepMessages = true;
    private volatile AtomicInteger permits = new AtomicInteger(Integer.MAX_VALUE);

    public FakeSmtpServer() {
        try {
            serverSocket = new ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Thread.ofVirtual().start(this::acceptLoop);
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    public void reset() {
        attempts.clear();
        delivered.clear();
        acceptedCount.set(0);
        maxConnections.set(0);
        messages.clear();
        delay = Duration.ZERO;
        recipientPolicy = (recipient, attempt) -> null;
        dataPolicy = (recipient, attempt) -> null;
        keepMessages = true;
        permits = new AtomicInteger(Integer.MAX_VALUE);
    }

    public void acceptOnly(int count) {
        permits = new AtomicInteger(count);
    }

    public void acceptAll() {
        permits = new AtomicInteger(Integer.MAX_VALUE);
    }

    public void delay(Duration delay) {
        this.delay = delay;
    }

    public void replyToRecipient(Policy policy) {
        this.recipientPolicy = policy;
    }

    public void replyToData(Policy policy) {
        this.dataPolicy = policy;
    }

    public void keepMessages(boolean keepMessages) {
        this.keepMessages = keepMessages;
    }

    public int acceptedCount() {
        return acceptedCount.get();
    }

    public int deliveredTo(String recipient) {
        AtomicInteger count = delivered.get(recipient);
        return count == null ? 0 : count.get();
    }

    public int attemptsFor(String recipient) {
        AtomicInteger count = attempts.get(recipient);
        return count == null ? 0 : count.get();
    }

    public int distinctRecipients() {
        return delivered.size();
    }

    public int duplicateCount() {
        return delivered.values().stream().mapToInt(count -> count.get() - 1).sum();
    }

    public int maxConnections() {
        return maxConnections.get();
    }

    public List<String> messages() {
        return List.copyOf(messages);
    }

    @Override
    public void close() throws IOException {
        serverSocket.close();
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                Thread.ofVirtual().start(() -> serve(socket));
            } catch (SocketException e) {
                return;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private void serve(Socket socket) {
        maxConnections.accumulateAndGet(openConnections.incrementAndGet(), Math::max);
        try (socket;
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = socket.getOutputStream()) {
            socket.setTcpNoDelay(true);
            reply(out, "220 fake");
            String recipient = null;
            String line;
            while ((line = in.readLine()) != null) {
                String command = line.toUpperCase();
                if (command.startsWith("EHLO") || command.startsWith("HELO")) {
                    reply(out, "250 fake");
                } else if (command.startsWith("RCPT TO:")) {
                    recipient = line.substring(line.indexOf('<') + 1, line.indexOf('>'));
                    int attempt = attempts.computeIfAbsent(recipient, key -> new AtomicInteger())
                            .incrementAndGet();
                    String rejection = recipientPolicy.replyFor(recipient, attempt);
                    reply(out, rejection == null ? "250 2.1.5 OK" : rejection);
                } else if (command.equals("DATA")) {
                    reply(out, "354 go");
                    String message = readMessage(in);
                    Thread.sleep(delay);
                    if (permits.getAndDecrement() <= 0) {
                        in.readLine();
                        return;
                    }
                    String rejection = dataPolicy.replyFor(recipient, attemptsFor(recipient));
                    if (rejection == null || rejection.equals(DROP_AFTER_ACCEPT)) {
                        accept(recipient, message);
                    }
                    if (DROP_AFTER_ACCEPT.equals(rejection)) {
                        return;
                    }
                    reply(out, rejection == null ? "250 2.0.0 OK" : rejection);
                } else if (command.equals("QUIT")) {
                    reply(out, "221 bye");
                    return;
                } else {
                    reply(out, "250 OK");
                }
            }
        } catch (IOException e) {
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            openConnections.decrementAndGet();
        }
    }

    private void accept(String recipient, String message) {
        if (keepMessages) {
            messages.add(message);
        }
        delivered.computeIfAbsent(recipient, key -> new AtomicInteger()).incrementAndGet();
        acceptedCount.incrementAndGet();
    }

    private static String readMessage(BufferedReader in) throws IOException {
        StringBuilder message = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null && !line.equals(".")) {
            message.append(line).append('\n');
        }
        return message.toString();
    }

    private static void reply(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
