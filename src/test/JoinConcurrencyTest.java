package test;

import common.Message;
import common.Protocol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 동시 입장(JOIN) 시험 도구 (5번: 프로토콜·테스트).
 * 서버 방 락(synchronized (room)) 안에서 정원·닉네임 검사와 추가가 한 번에 처리되는지 확인한다.
 *
 * 실행: 서버를 먼저 켠 뒤
 *   java -cp out test.JoinConcurrencyTest [서버주소] [포트]   (생략하면 127.0.0.1 5050)
 *
 * 시험
 *   1) 4명 있는 방에 10명 동시 JOIN   → 기대: 성공 1, ROOM_FULL 9  (정원 5명)
 *   2) 같은 닉네임 5명 동시 JOIN      → 기대: 성공 1, DUP_NICK 4
 *
 * 동시에 보내는 방법
 *   - 모든 연결을 먼저 맺어 둔다 (연결 시간 차이 제거)
 *   - 스레드마다 준비가 끝나면 CountDownLatch(1)에서 기다리다가, 신호 한 번에 JOIN을 같이 보낸다
 */
public final class JoinConcurrencyTest {

    private static final int TIMEOUT_MS = 5000;

    private static String host = "127.0.0.1";
    private static int port = 5050;
    private static int failed = 0;

    private JoinConcurrencyTest() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 1) host = args[0];
        if (args.length >= 2) port = Integer.parseInt(args[1]);
        System.out.println("서버 " + host + ":" + port + " 동시 입장 시험 시작");
        System.out.println();

        runCase("시험 1: 4명 있는 방에 10명 동시 JOIN", 3, 10, false, 1, "ROOM_FULL", 9);
        runCase("시험 2: 같은 닉네임 5명 동시 JOIN", 0, 5, true, 1, "DUP_NICK", 4);

        System.out.println(failed == 0 ? "전체 통과" : "실패 " + failed + "건");
        System.exit(failed == 0 ? 0 : 1);
    }

    /**
     * @param preMembers 방장 말고 미리 넣어 둘 사람 수
     * @param joiners    동시에 JOIN할 사람 수
     * @param sameNick   true면 모두 같은 닉네임으로 JOIN
     */
    private static void runCase(String title, int preMembers, int joiners, boolean sameNick,
                                int expectOk, String expectErr, int expectErrCount) throws Exception {
        System.out.println("[" + title + "]");
        List<Conn> all = new ArrayList<>();
        try {
            // 방장이 방을 만든다
            Conn hostConn = new Conn();
            all.add(hostConn);
            hostConn.send(Protocol.build(Protocol.CREATE, "host", "test"));
            Message created = hostConn.waitReply(Protocol.CREATE);
            if (!Protocol.OK.equals(created.command)) {
                System.out.println("  방 생성 실패: " + created.command + " " + created.field(0));
                failed++;
                return;
            }
            String roomId = created.field(1);
            System.out.println("  " + roomId + "번 방 생성");

            // 미리 들어갈 사람 (한 명씩 차례로)
            for (int i = 1; i <= preMembers; i++) {
                Conn c = new Conn();
                all.add(c);
                c.send(Protocol.build(Protocol.JOIN, roomId, "pre" + i));
                Message r = c.waitReply(Protocol.JOIN);
                if (!Protocol.OK.equals(r.command)) {
                    System.out.println("  사전 입장 실패: pre" + i + " " + r.field(0));
                    failed++;
                    return;
                }
            }
            System.out.println("  현재 인원 " + (1 + preMembers) + "명, " + joiners + "명 동시 JOIN");

            // 동시에 들어갈 사람: 연결부터 모두 맺어 둔다
            List<Conn> racers = new ArrayList<>();
            for (int i = 0; i < joiners; i++) {
                Conn c = new Conn();
                all.add(c);
                racers.add(c);
            }

            CountDownLatch ready = new CountDownLatch(joiners);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(joiners);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < joiners; i++) {
                Conn c = racers.get(i);
                String nick = sameNick ? "same" : "user" + (i + 1);
                String line = Protocol.build(Protocol.JOIN, roomId, nick);
                results.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();          // 신호가 올 때까지 대기
                    c.send(line);
                    Message r = c.waitReply(Protocol.JOIN);
                    return Protocol.OK.equals(r.command) ? "OK" : r.field(0);
                }));
            }
            ready.await();
            start.countDown();              // 동시에 출발

            Map<String, Integer> count = new TreeMap<>();
            for (Future<String> f : results) {
                count.merge(f.get(), 1, Integer::sum);
            }
            pool.shutdown();

            int ok = count.getOrDefault("OK", 0);
            int err = count.getOrDefault(expectErr, 0);
            System.out.println("  결과: " + count);
            System.out.println("  기대: {OK=" + expectOk + ", " + expectErr + "=" + expectErrCount + "}");
            System.out.println("  방 최종 인원: " + (1 + preMembers + ok) + "/5");
            boolean pass = ok == expectOk && err == expectErrCount && count.size() <= 2;
            System.out.println("  => " + (pass ? "통과" : "실패"));
            if (!pass) failed++;
        } finally {
            // 방장 연결을 먼저 닫지 않고 전부 닫는다 (방장 퇴장 → 방 종료)
            for (Conn c : all) {
                c.close();
            }
            System.out.println();
            Thread.sleep(200);  // 서버 정리 시간
        }
    }

    /** 서버 연결 하나. 한 줄 보내고, 원하는 응답 줄이 올 때까지 다른 줄(ROOM_LIST, MENU 등)은 건너뛴다. */
    private static final class Conn {
        private final Socket socket;
        private final BufferedReader in;
        private final PrintWriter out;

        Conn() throws IOException {
            socket = new Socket(host, port);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(TIMEOUT_MS);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
        }

        void send(String line) {
            out.print(line + "\n");
            out.flush();
        }

        /** OK|명령... 또는 ERR|코드 줄을 돌려준다. */
        Message waitReply(String command) throws IOException {
            while (true) {
                String line;
                try {
                    line = in.readLine();
                } catch (SocketTimeoutException e) {
                    return new Message(Protocol.ERR, new String[]{"TIMEOUT"});
                }
                if (line == null) {
                    return new Message(Protocol.ERR, new String[]{"DISCONNECTED"});
                }
                Message m = Protocol.parse(line);
                if (Protocol.ERR.equals(m.command)) {
                    return m;
                }
                if (Protocol.OK.equals(m.command) && command.equals(m.field(0))) {
                    return m;
                }
            }
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
