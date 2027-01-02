/*
 * Copyright 2026 IntelliStream AS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Native JSON-over-WebSocket load generator for Micronaut 5 (pure JDK 25 + virtual threads,
 * zero external dependencies). Mirrors benchmark/WsLoadTest.java's exact methodology so results
 * are directly comparable against the Spring Boot 4 / Tomcat / STOMP baseline.
 *
 * Example:
 *   java benchmark/JsonWsLoadTest.java \
 *     --port 8090 --dst-hosts 127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4 \
 *     --conns 100000 --room-size 50 --duration 30 --send-rate 1.0 \
 *     --bearer <token> --server-pid <pid> --report benchmark/results/mn5-100k.json
 */
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JsonWsLoadTest {

    static String[] dstHosts = {"127.0.0.1"};
    static int port = 8090;
    static int conns = 1000;
    static int roomSize = 50;
    static int durationSeconds = 30;
    static double sendRate = 1.0;
    static int inFlight = 0;
    static int connectConcurrency = 512;
    static String bearer = "";
    static long serverPid = -1;
    static String reportPath = "benchmark/results/mn5-last.json";

    static long[] roomIds;
    static HttpClient[] pools;
    static final List<Conn> allConns = new ArrayList<>();
    static final java.util.concurrent.ConcurrentLinkedQueue<Conn> liveReceivers = new java.util.concurrent.ConcurrentLinkedQueue<>();
    static final AtomicInteger established = new AtomicInteger();
    static final AtomicInteger connectFailures = new AtomicInteger();
    static final AtomicInteger unexpectedCloses = new AtomicInteger();
    static volatile boolean closingDown = false;
    static final LongArrayRecorder setupMicros = new LongArrayRecorder(2_000_000);
    static final LongArrayRecorder deliveryMicros = new LongArrayRecorder(4_000_000);
    static final LongAdder msgsSent = new LongAdder();
    static final LongAdder expectedDeliveriesAdder = new LongAdder();
    static final LongAdder deliveriesReceived = new LongAdder();
    static final ConcurrentHashMap<Long, AtomicInteger> connectedByRoom = new ConcurrentHashMap<>();
    static final AtomicLong seqGen = new AtomicLong();
    static final ConcurrentHashMap<Long, Long> sendNanoBySeq = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<Long, Semaphore> inFlightByRoom = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<Long, AtomicInteger> pendingReceiversBySeq = new ConcurrentHashMap<>();
    static volatile boolean measuring = false;

    static final Pattern TAG_PATTERN = Pattern.compile("BENCH:(\\d+):(\\d+)");

    public static void main(String[] args) throws Exception {
        parseArgs(args);
        int roomsNeeded = (conns + roomSize - 1) / roomSize;
        System.out.printf(Locale.ROOT,
                "== Micronaut 5 JSON-WS Load Test ==%n conns=%d roomSize=%d rooms=%d dstHosts=%s duration=%ds sendRate=%.2f inFlight=%d%n",
                conns, roomSize, roomsNeeded, String.join(",", dstHosts), durationSeconds, sendRate, inFlight);

        pools = new HttpClient[dstHosts.length];
        for (int i = 0; i < dstHosts.length; i++) {
            pools[i] = HttpClient.newBuilder()
                    .executor(Executors.newVirtualThreadPerTaskExecutor())
                    .connectTimeout(Duration.ofSeconds(20))
                    .build();
        }

        roomIds = setupRooms(roomsNeeded);
        System.out.printf(" provisioned %d rooms in Postgres 18%n", roomIds.length);

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        var sampler = new ResourceSampler(serverPid);
        sched.scheduleAtFixedRate(sampler, 0, 1, TimeUnit.SECONDS);
        // Periodic ping keeps silent receivers under the server's 75s read-idle sweeper on long runs
        sched.scheduleAtFixedRate(JsonWsLoadTest::pingSweep, 25, 25, TimeUnit.SECONDS);

        long t0 = System.nanoTime();
        connectAndSubscribeAll(roomsNeeded);
        long connectMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf(Locale.ROOT,
                " CONNECT+SUB done: established=%d/%d failures=%d in %d ms (setup p50=%.2fms p99=%.2fms)%n",
                established.get(), conns, connectFailures.get(), connectMs,
                setupMicros.percentile(0.50) / 1000.0, setupMicros.percentile(0.99) / 1000.0);

        if (established.get() == 0) {
            System.err.println("No connections established; aborting");
            System.exit(2);
        }

        // Let subscriptions settle briefly and capture idle RSS before steady traffic
        Thread.sleep(2000);
        sampler.sampleOnce();
        double idleRssMiB = sampler.lastRssMiB;
        System.out.printf(Locale.ROOT, " idle-connected RSS=%.1f MiB (%.1f KiB/conn)%n",
                idleRssMiB, (idleRssMiB * 1024.0) / Math.max(1, established.get()));

        // Steady-state fan-out phase
        measuring = true;
        long steadyStart = System.nanoTime();
        runSteady(roomsNeeded);
        // Drain tail deliveries briefly
        Thread.sleep(1500);
        measuring = false;
        double steadySec = Math.max(0.001, (System.nanoTime() - steadyStart - 1_500_000_000L) / 1e9);

        long sent = msgsSent.sum();
        long expectedDeliveries = expectedDeliveriesAdder.sum();
        long received = deliveriesReceived.sum();
        long dropped = Math.max(0, expectedDeliveries - received);
        double delivPerSec = received / steadySec;
        double p50Ms = deliveryMicros.percentile(0.50) / 1000.0;
        double p95Ms = deliveryMicros.percentile(0.95) / 1000.0;
        double p99Ms = deliveryMicros.percentile(0.99) / 1000.0;
        double maxMs = deliveryMicros.max() / 1000.0;

        sampler.sampleOnce();
        System.out.printf(Locale.ROOT,
                " STEADY done: sent=%d expected=%d received=%d dropped=%d rate=%.0f deliv/s p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms%n",
                sent, expectedDeliveries, received, dropped, delivPerSec, p50Ms, p95Ms, p99Ms, maxMs);
        System.out.printf(Locale.ROOT,
                " SERVER RAM: peakRSS=%.1f MiB VmHWM=%.1f MiB peakCPU=%.1f%% (%.1f KiB/conn peak)%n",
                sampler.peakRssMiB, sampler.vmHwmMiB, sampler.peakCpuPct,
                (sampler.peakRssMiB * 1024.0) / Math.max(1, established.get()));

        writeReport(roomsNeeded, connectMs, idleRssMiB, sent, expectedDeliveries, received, dropped,
                delivPerSec, p50Ms, p95Ms, p99Ms, maxMs, sampler);

        sched.shutdownNow();
        closeAll();
        System.exit(0);
    }

    static long[] setupRooms(int count) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://" + dstHosts[0] + ":" + port + "/api/bench/setup-rooms?count=" + count))
                .header("Authorization", "Bearer " + bearer)
                .POST(HttpRequest.BodyPublishers.noBody())
                .timeout(Duration.ofSeconds(60))
                .build();
        var resp = pools[0].send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("setup-rooms failed: HTTP " + resp.statusCode() + " " + resp.body());
        }
        var m = Pattern.compile("\\d+").matcher(resp.body());
        List<Long> ids = new ArrayList<>(count);
        while (m.find()) {
            ids.add(Long.parseLong(m.group()));
        }
        if (ids.size() < count) {
            throw new IllegalStateException("Expected " + count + " rooms, got " + ids.size());
        }
        long[] out = new long[count];
        for (int i = 0; i < count; i++) out[i] = ids.get(i);
        return out;
    }

    static void connectAndSubscribeAll(int roomsNeeded) throws Exception {
        Semaphore gate = new Semaphore(connectConcurrency);
        CountDownLatch latch = new CountDownLatch(conns);
        Conn[] arr = new Conn[conns];
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < conns; i++) {
                final int idx = i;
                final int roomIdx = i / roomSize;
                final long roomId = roomIds[roomIdx];
                final boolean isSender = (i % roomSize) == 0;
                final int hostIdx = i % dstHosts.length;
                gate.acquire();
                exec.submit(() -> {
                    long startNs = System.nanoTime();
                    try {
                        URI uri = URI.create("ws://" + dstHosts[hostIdx] + ":" + port + "/ws");
                        CountDownLatch ackLatch = new CountDownLatch(1);
                        Conn c = new Conn(idx, roomId, isSender, ackLatch);
                        WebSocket ws = pools[hostIdx].newWebSocketBuilder()
                                .header("Authorization", "Bearer " + bearer)
                                .connectTimeout(Duration.ofSeconds(20))
                                .buildAsync(uri, c)
                                .get(25, TimeUnit.SECONDS);
                        c.ws = ws;
                        ws.sendText("{\"op\":\"sub\",\"id\":\"r\",\"dest\":\"/topic/channels/" + roomId + "\",\"ack\":true}", true)
                                .get(15, TimeUnit.SECONDS);
                        if (!ackLatch.await(15, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for sub ack");
                        }
                        long elapsedUs = (System.nanoTime() - startNs) / 1000;
                        setupMicros.record(elapsedUs);
                        arr[idx] = c;
                        if (!isSender) liveReceivers.add(c);
                        established.incrementAndGet();
                    } catch (Throwable t) {
                        if (connectFailures.incrementAndGet() <= 5) {
                            System.err.println("  connect fail #" + idx + ": " + t.getMessage());
                        }
                    } finally {
                        gate.release();
                        latch.countDown();
                    }
                });
            }
            latch.await();
        }
        for (Conn c : arr) {
            if (c != null) {
                allConns.add(c);
                connectedByRoom.computeIfAbsent(c.roomId, k -> new AtomicInteger()).incrementAndGet();
            }
        }
    }

    static void runSteady(int roomsNeeded) throws Exception {
        List<Conn> senders = new ArrayList<>(roomsNeeded);
        for (Conn c : allConns) {
            if (c.isSender) senders.add(c);
        }
        long endNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(durationSeconds);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < senders.size(); i++) {
                final Conn sender = senders.get(i);
                final int staggerMs = (int) ((i * 1000L) / Math.max(1, senders.size()));
                if (inFlight > 0) {
                    inFlightByRoom.put(sender.roomId, new Semaphore(inFlight));
                }
                exec.submit(() -> {
                    try {
                        if (staggerMs > 0) Thread.sleep(staggerMs);
                        long intervalNs = sendRate > 0 ? (long) (1e9 / sendRate) : 0;
                        long nextSend = System.nanoTime();
                        while (System.nanoTime() < endNs) {
                            if (inFlight > 0) {
                                Semaphore sem = inFlightByRoom.get(sender.roomId);
                                if (!sem.tryAcquire(500, TimeUnit.MILLISECONDS)) continue;
                            }
                            int actualMembers = connectedByRoom.getOrDefault(sender.roomId, new AtomicInteger(roomSize)).get();
                            long seq = seqGen.incrementAndGet();
                            long now = System.nanoTime();
                            sendNanoBySeq.put(seq, now);
                            pendingReceiversBySeq.put(seq, new AtomicInteger(actualMembers));
                            String frame = "{\"op\":\"send\",\"dest\":\"/app/bench/" + sender.roomId
                                    + "/echo\",\"body\":\"BENCH:" + sender.roomId + ":" + seq + "\"}";
                            sender.ws.sendText(frame, true).join();
                            msgsSent.increment();
                            expectedDeliveriesAdder.add(actualMembers);
                            if (inFlight == 0 && intervalNs > 0) {
                                nextSend += intervalNs;
                                long sleepNs = nextSend - System.nanoTime();
                                if (sleepNs > 0) {
                                    Thread.sleep(sleepNs / 1_000_000L, (int) (sleepNs % 1_000_000L));
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                });
            }
        }
    }

    static void pingSweep() {
        if (closingDown) return;
        for (Conn c : liveReceivers) {
            WebSocket ws = c.ws;
            if (ws != null && !ws.isOutputClosed()) {
                try { ws.sendText("{\"op\":\"ping\"}", true); } catch (Throwable ignored) {}
            }
        }
    }

    static void closeAll() {
        closingDown = true;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Conn c : allConns) {
                exec.submit(() -> {
                    try { c.ws.sendClose(WebSocket.NORMAL_CLOSURE, "done"); } catch (Throwable ignored) {}
                });
            }
        }
    }

    static final class Conn implements WebSocket.Listener {
        final int idx;
        final long roomId;
        final boolean isSender;
        final CountDownLatch ackLatch;
        volatile WebSocket ws;
        final StringBuilder buf = new StringBuilder(256);

        Conn(int idx, long roomId, boolean isSender, CountDownLatch ackLatch) {
            this.idx = idx;
            this.roomId = roomId;
            this.isSender = isSender;
            this.ackLatch = ackLatch;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String msg = buf.toString();
                buf.setLength(0);
                if (ackLatch.getCount() > 0 && msg.contains("\"op\":\"ack\"")) {
                    ackLatch.countDown();
                } else if (measuring && msg.contains("BENCH:")) {
                    Matcher m = TAG_PATTERN.matcher(msg);
                    if (m.find()) {
                        long rid = Long.parseLong(m.group(1));
                        long seq = Long.parseLong(m.group(2));
                        Long sentNs = sendNanoBySeq.get(seq);
                        if (sentNs != null) {
                            deliveryMicros.record((System.nanoTime() - sentNs) / 1000);
                        }
                        deliveriesReceived.increment();
                        AtomicInteger rem = pendingReceiversBySeq.get(seq);
                        if (rem != null && rem.decrementAndGet() == 0) {
                            pendingReceiversBySeq.remove(seq);
                            sendNanoBySeq.remove(seq);
                            if (inFlight > 0) {
                                Semaphore sem = inFlightByRoom.get(rid);
                                if (sem != null) sem.release();
                            }
                        }
                    }
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (!closingDown) {
                unexpectedCloses.incrementAndGet();
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (!closingDown) {
                unexpectedCloses.incrementAndGet();
            }
        }
    }

    static final class LongArrayRecorder {
        final long[] values;
        final AtomicInteger count = new AtomicInteger();
        final AtomicLong maxVal = new AtomicLong();

        LongArrayRecorder(int cap) {
            this.values = new long[cap];
        }

        void record(long v) {
            if (v < 0) v = 0;
            maxVal.accumulateAndGet(v, Math::max);
            int i = count.getAndIncrement();
            // Ring-buffer overwrite once full so percentiles cover steady-state tail instead of only warmup
            values[Math.floorMod(i, values.length)] = v;
        }

        long percentile(double p) {
            int n = Math.min(count.get(), values.length);
            if (n == 0) return 0;
            long[] copy = Arrays.copyOf(values, n);
            Arrays.sort(copy);
            int idx = Math.min(n - 1, Math.max(0, (int) Math.floor(p * n)));
            return copy[idx];
        }

        long max() {
            return maxVal.get();
        }
    }

    static final class ResourceSampler implements Runnable {
        final long pid;
        volatile double lastRssMiB = 0;
        volatile double peakRssMiB = 0;
        volatile double vmHwmMiB = 0;
        volatile double peakCpuPct = 0;
        long prevProcJiffies = -1;
        long prevWallNs = -1;

        ResourceSampler(long pid) {
            this.pid = pid;
        }

        @Override
        public void run() {
            sampleOnce();
        }

        void sampleOnce() {
            if (pid <= 0) return;
            try {
                for (String line : Files.readAllLines(Path.of("/proc/" + pid + "/status"))) {
                    if (line.startsWith("VmRSS:")) {
                        double mib = parseKb(line) / 1024.0;
                        lastRssMiB = mib;
                        if (mib > peakRssMiB) peakRssMiB = mib;
                    } else if (line.startsWith("VmHWM:")) {
                        double mib = parseKb(line) / 1024.0;
                        if (mib > vmHwmMiB) vmHwmMiB = mib;
                    }
                }
                String stat = Files.readString(Path.of("/proc/" + pid + "/stat"));
                int rparen = stat.lastIndexOf(')');
                String[] parts = stat.substring(rparen + 2).split(" ");
                long utime = Long.parseLong(parts[11]);
                long stime = Long.parseLong(parts[12]);
                long totalJiffies = utime + stime;
                long now = System.nanoTime();
                if (prevProcJiffies >= 0 && now > prevWallNs) {
                    double dtSec = (now - prevWallNs) / 1e9;
                    double cpuPct = ((totalJiffies - prevProcJiffies) / 100.0) / dtSec * 100.0;
                    if (cpuPct > peakCpuPct) peakCpuPct = cpuPct;
                }
                prevProcJiffies = totalJiffies;
                prevWallNs = now;
            } catch (Exception ignored) {
            }
        }

        private static long parseKb(String line) {
            String digits = line.replaceAll("[^0-9]", "");
            return digits.isEmpty() ? 0L : Long.parseLong(digits);
        }
    }

    static void writeReport(int rooms, long connectMs, double idleRssMiB, long sent, long expected,
                            long received, long dropped, double delivPerSec, double p50Ms, double p95Ms,
                            double p99Ms, double maxMs, ResourceSampler sampler) throws Exception {
        Path p = Path.of(reportPath);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        String json = String.format(Locale.ROOT, """
                {
                  "framework": "micronaut-5.2.10-netty-json-ws",
                  "connsTarget": %d,
                  "connsEstablished": %d,
                  "connectFailures": %d,
                  "unexpectedCloses": %d,
                  "rooms": %d,
                  "roomSize": %d,
                  "connectMs": %d,
                  "setupP50Ms": %.3f,
                  "setupP99Ms": %.3f,
                  "msgsSent": %d,
                  "deliveriesExpected": %d,
                  "deliveriesReceived": %d,
                  "dropped": %d,
                  "deliveriesPerSec": %.1f,
                  "deliveryP50Ms": %.3f,
                  "deliveryP95Ms": %.3f,
                  "deliveryP99Ms": %.3f,
                  "deliveryMaxMs": %.3f,
                  "idleRssMiB": %.1f,
                  "peakRssMiB": %.1f,
                  "vmHwmMiB": %.1f,
                  "peakCpuPct": %.1f,
                  "kibPerConnIdle": %.2f,
                  "kibPerConnPeak": %.2f
                }
                """,
                conns, established.get(), connectFailures.get(), unexpectedCloses.get(), rooms, roomSize, connectMs,
                setupMicros.percentile(0.50) / 1000.0, setupMicros.percentile(0.99) / 1000.0,
                sent, expected, received, dropped, delivPerSec, p50Ms, p95Ms, p99Ms, maxMs,
                idleRssMiB, sampler.peakRssMiB, sampler.vmHwmMiB, sampler.peakCpuPct,
                (idleRssMiB * 1024.0) / Math.max(1, established.get()),
                (sampler.peakRssMiB * 1024.0) / Math.max(1, established.get()));
        Files.writeString(p, json);
        System.out.println(" wrote report: " + p);
    }

    static void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dst-hosts" -> dstHosts = args[++i].split(",");
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--conns" -> conns = Integer.parseInt(args[++i]);
                case "--room-size" -> roomSize = Integer.parseInt(args[++i]);
                case "--duration" -> durationSeconds = Integer.parseInt(args[++i]);
                case "--send-rate" -> sendRate = Double.parseDouble(args[++i]);
                case "--in-flight" -> inFlight = Integer.parseInt(args[++i]);
                case "--connect-concurrency" -> connectConcurrency = Integer.parseInt(args[++i]);
                case "--bearer" -> bearer = args[++i];
                case "--server-pid" -> serverPid = Long.parseLong(args[++i]);
                case "--report" -> reportPath = args[++i];
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
    }
}
