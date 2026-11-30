package server;

import common.ErrorCode;
import common.Message;
import common.Protocol;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 2번(주문·마감)과 3번(연결·세션) 코드에 연결되는 자리를 한곳에 모은 클래스.
 * 담당자와 확인이 끝나면 이 파일 안쪽만 바꾸면 되고, 방 관리·요청 분배 코드는 고치지 않아도 된다.
 * null을 돌려주는 메서드는 "아직 보낼 내용이 없음"을 뜻하며, 그 메시지는 보내지 않는다.
 */
final class TeamHooks {

    private final OrderManager orders = new OrderManager();
    private volatile RoomManager rooms;
    private final SessionManager sessions = new SessionManager();
    private final TokenManager tokens = new TokenManager();
    private final ReconnectManager reconnectManager = new ReconnectManager(sessions, tokens);
    private final SessionScheduler sessionScheduler = new SessionScheduler(sessions);
    private final Map<ClientHandler, Session> sessionsByClient = new ConcurrentHashMap<>();
    private final Map<String, Session> sessionsByToken = new ConcurrentHashMap<>();
    private final Map<String, Room> roomsByToken = new ConcurrentHashMap<>();

    void connect(RoomManager rooms) {
        this.rooms = rooms;
    }

    // ===== 3번: 연결·세션 =====

    /** CREATE·JOIN 성공 때 토큰과 세션을 함께 등록한다. */
    String issueToken(ClientHandler client, Room room, String nickname) {
        String token = tokens.generateToken();
        Session session = sessions.createSession(nickname, String.valueOf(room.id()), token);
        sessionsByClient.put(client, session);
        sessionsByToken.put(token, session);
        roomsByToken.put(token, room);
        return token;
    }

    /** RECONNECT 성공 시 방의 끊긴 연결을 새 연결로 교체한다. */
    void reconnect(ClientHandler client, String token) {
        Session session = sessionsByToken.get(token);
        Room room = roomsByToken.get(token);
        if (session == null || room == null) {
            client.send(Protocol.error(session == null
                    ? ErrorCode.INVALID_TOKEN
                    : ErrorCode.NO_ROOM));
            return;
        }

        synchronized (room) {
            if (room.isDeleted()
                    || !room.hasMember(session.getNickname())
                    || !String.valueOf(room.id()).equals(session.getRoomId())) {
                removeSession(session);
                client.send(Protocol.error(ErrorCode.NO_ROOM));
                return;
            }

            Session reconnected = reconnectManager.reconnect(token);
            if (reconnected == null) {
                client.send(Protocol.error(ErrorCode.INVALID_TOKEN));
                return;
            }

            String nickname = reconnected.getNickname();
            room.add(nickname, client);
            client.enterRoom(room, nickname);
            sessionsByClient.put(client, reconnected);
            client.send(Protocol.ok(Protocol.RECONNECT));
            sendIfPresent(client, menuLine());
            sendIfPresent(client, orders.reconnectStateLine(room));
        }
    }

    /** 끊긴 세션을 재접속 유예 상태로 바꾸고 만료 검사를 예약한다. */
    boolean onConnectionLost(ClientHandler client) {
        Session session = sessionsByClient.remove(client);
        if (session == null) {
            return false;
        }
        session.disconnect();
        sessionScheduler.scheduleExpiration(session);
        return true;
    }

    /** PONG. 3번의 연결 확인으로 넘긴다 (PING 사용 여부 확인 후). */
    void pong(ClientHandler client) {
    }

    // ===== 2번: 주문·마감 =====

    /** CREATE·JOIN 뒤 보낼 MENU 한 줄. 2번의 메뉴판이 나오면 Protocol.menu(...)로 만든다. */
    String menuLine() {
        return orders.menuLine();
    }

    /** 이 방의 현재 STATUS 한 줄 (방 락 안에서 불린다). 2번의 집계가 나오면 Protocol.status(...)로 만든다. */
    String statusLine(Room room) {
        return orders.statusLine(room);
    }

    /** 멤버가 나갔을 때 (방 락 안). 2번: 마감 전이면 그 사람 주문 삭제. */
    void onMemberLeft(Room room, String nickname) {
        orders.onMemberLeft(room, nickname);
        removeSessions(session -> session.getRoomId().equals(String.valueOf(room.id()))
                && session.getNickname().equals(nickname));
    }

    /** 방장이 나가 방이 없어졌을 때 (방 락 안). 2번: 방 주문 정리, 3번: 세션 정리. */
    void onRoomEnded(Room room) {
        orders.onRoomEnded(room);
        removeSessions(session -> session.getRoomId().equals(String.valueOf(room.id())));
    }

    /**
     * ORDER·CANCEL·CLEAR·CLOSE (방 안에 있는지는 확인이 끝난 상태).
     * 2번 메서드로 넘긴다. NOT_HOST·CLOSED·INVALID_MENU 검사와 STATUS·FINAL 전송도 2번 쪽 (확인 대기).
     */
    void orderCommand(ClientHandler client, Room room, Message message) {
        boolean closedNow = orders.handle(client, room, message);
        RoomManager roomManager = rooms;
        if (closedNow && roomManager != null) {
            roomManager.pushRoomList();
        }
    }

    private void removeSessions(java.util.function.Predicate<Session> predicate) {
        for (Session session : new ArrayList<>(sessionsByToken.values())) {
            if (predicate.test(session)) {
                removeSession(session);
            }
        }
    }

    private void removeSession(Session session) {
        sessions.removeSession(session.getSessionId());
        sessionsByToken.remove(session.getToken(), session);
        roomsByToken.remove(session.getToken());
        for (Map.Entry<ClientHandler, Session> entry : new ArrayList<>(sessionsByClient.entrySet())) {
            if (entry.getValue() == session) {
                sessionsByClient.remove(entry.getKey(), session);
            }
        }
    }

    private static void sendIfPresent(ClientHandler client, String line) {
        if (line != null) {
            client.send(line);
        }
    }
}
