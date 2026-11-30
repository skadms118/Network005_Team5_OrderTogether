package server;

import common.ErrorCode;
import common.MenuItem;
import common.Message;
import common.Protocol;
import common.StatusInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 2번 담당: 주문·마감 관리.
 *   - 고정 메뉴판 (MENU)
 *   - ORDER · CANCEL · CLEAR · CLOSE 처리
 *   - 사람별 주문, 메뉴별 수량, 총금액 집계 (STATUS · FINAL)
 *   - 나간 사람 주문 정리
 *
 * 동기화: 주문을 바꾸거나 읽을 때는 항상 방 락(synchronized (room))을 잡는다.
 *   1번 방 관리 코드와 같은 락을 쓰므로, "마감하는 순간 들어온 주문"이나
 *   "주문하는 순간 나간 사람" 같은 경우에도 순서가 꼬이지 않는다.
 *   STATUS도 같은 락 안에서 만들고 보내므로, 반쯤 바뀐 현황이 전송되지 않는다.
 */
final class OrderManager {

    /** 한 메뉴를 한 번에 주문할 수 있는 최대 수량 (너무 큰 수로 금액이 넘치는 것 방지) */
    static final int MAX_QTY = 99;

    /** 고정 메뉴판 (메뉴ID → 메뉴). 이름에 | , : 를 쓰면 안 된다. */
    private static final Map<Integer, MenuItem> MENU = new LinkedHashMap<>();
    static {
        add(1, "후라이드치킨", 18000);
        add(2, "양념치킨", 19000);
        add(3, "간장치킨", 19000);
        add(4, "반반치킨", 19000);
        add(5, "치즈볼", 5000);
        add(6, "감자튀김", 4000);
        add(7, "콜라 1.25L", 2500);
        add(8, "사이다 1.25L", 2500);
    }

    private static void add(int id, String name, int price) {
        MENU.put(id, new MenuItem(id, name, price));
    }

    /** 방별 주문: 방 → (닉네임 → (메뉴ID → 수량)). 안쪽 Map은 방 락 안에서만 만진다. */
    private final Map<Room, Map<String, Map<Integer, Integer>>> orders = new ConcurrentHashMap<>();

    /** MENU|1:후라이드치킨:18000,... 한 줄 */
    String menuLine() {
        return Protocol.menu(List.copyOf(MENU.values()));
    }

    /**
     * ORDER · CANCEL · CLEAR · CLOSE 하나를 처리한다.
     * 성공하면 요청자에게 OK|명령, 방 전체에 STATUS 또는 FINAL을 보낸다.
     *
     * @return 마감이 성공해서 로비의 방 목록을 다시 보내야 하면 true
     */
    boolean handle(ClientHandler client, Room room, Message message) {
        synchronized (room) {
            String nick = client.nickname();
            if (room.isDeleted() || !room.hasMember(nick)) {
                client.send(Protocol.error(ErrorCode.NOT_IN_ROOM));
                return false;
            }
            return switch (message.command) {
                case Protocol.ORDER -> order(client, room, nick, message.field(0));
                case Protocol.CANCEL -> cancel(client, room, nick);
                case Protocol.CLEAR -> clear(client, room, nick);
                case Protocol.CLOSE -> close(client, room, nick);
                default -> {
                    client.send(Protocol.error(ErrorCode.BAD_REQUEST));
                    yield false;
                }
            };
        }
    }

    /** ORDER|1:2,3:1 : 내 주문을 통째로 바꾼다. */
    private boolean order(ClientHandler client, Room room, String nick, String text) {
        if (room.isClosed()) {
            client.send(Protocol.error(ErrorCode.CLOSED));
            return false;
        }
        Map<Integer, Integer> parsed = Protocol.parseOrder(text);
        if (parsed == null || parsed.isEmpty() || !isValidOrder(parsed)) {
            client.send(Protocol.error(ErrorCode.INVALID_MENU));
            return false;
        }
        roomOrders(room).put(nick, new TreeMap<>(parsed));
        client.send(Protocol.ok(Protocol.ORDER));
        room.broadcast(statusLine(room));
        return false;
    }

    /** CANCEL : 내 주문을 지운다. */
    private boolean cancel(ClientHandler client, Room room, String nick) {
        if (room.isClosed()) {
            client.send(Protocol.error(ErrorCode.CLOSED));
            return false;
        }
        roomOrders(room).remove(nick);
        client.send(Protocol.ok(Protocol.CANCEL));
        room.broadcast(statusLine(room));
        return false;
    }

    /** CLEAR : 방 전체 주문을 지운다 (방장만). */
    private boolean clear(ClientHandler client, Room room, String nick) {
        if (!room.isHost(nick)) {
            client.send(Protocol.error(ErrorCode.NOT_HOST));
            return false;
        }
        if (room.isClosed()) {
            client.send(Protocol.error(ErrorCode.CLOSED));
            return false;
        }
        roomOrders(room).clear();
        client.send(Protocol.ok(Protocol.CLEAR));
        room.broadcast(statusLine(room));
        return false;
    }

    /** CLOSE : 주문을 마감하고 최종 주문표(FINAL)를 보낸다 (방장만). */
    private boolean close(ClientHandler client, Room room, String nick) {
        if (!room.isHost(nick)) {
            client.send(Protocol.error(ErrorCode.NOT_HOST));
            return false;
        }
        if (room.isClosed()) {
            client.send(Protocol.error(ErrorCode.CLOSED));
            return false;
        }
        room.setClosed(true);
        client.send(Protocol.ok(Protocol.CLOSE));
        room.broadcast(Protocol.finalOrder(summarize(room)));
        return true;
    }

    /** 이 방의 현재 STATUS 한 줄. 방 락 안에서 불러야 한다. */
    String statusLine(Room room) {
        return Protocol.status(summarize(room));
    }

    /** 현재 방 상태에 맞는 재접속 스냅샷을 만든다. */
    String reconnectStateLine(Room room) {
        StatusInfo status = summarize(room);
        return room.isClosed() ? Protocol.finalOrder(status) : Protocol.status(status);
    }

    /**
     * 사람별 주문, 메뉴별 수량, 총금액을 계산한다 (방 락 안).
     * 저장된 주문 목록 기준으로 집계한다. 마감 후 퇴장한 사람의 주문도 보존한다.
     */
    private StatusInfo summarize(Room room) {
        Map<String, Map<Integer, Integer>> byUser = new LinkedHashMap<>();
        Map<Integer, Integer> counts = new TreeMap<>();
        int total = 0;
        for (Map.Entry<String, Map<Integer, Integer>> entry : roomOrders(room).entrySet()) {
            Map<Integer, Integer> order = entry.getValue();
            if (order.isEmpty()) {
                continue;
            }
            byUser.put(entry.getKey(), new LinkedHashMap<>(order));
            for (Map.Entry<Integer, Integer> item : order.entrySet()) {
                counts.merge(item.getKey(), item.getValue(), Integer::sum);
                total += MENU.get(item.getKey()).price * item.getValue();
            }
        }
        return new StatusInfo(byUser, new LinkedHashMap<>(counts), total);
    }

    /** 마감 전 퇴장한 사람의 주문만 제거한다. */
    void onMemberLeft(Room room, String nickname) {
        if (!room.isClosed()) {
            roomOrders(room).remove(nickname);
        }
    }

    /** 방 종료 시 주문을 정리한다. */
    void onRoomEnded(Room room) {
        orders.remove(room);
    }

    private Map<String, Map<Integer, Integer>> roomOrders(Room room) {
        return orders.computeIfAbsent(room, r -> new LinkedHashMap<>());
    }

    private static boolean isValidOrder(Map<Integer, Integer> order) {
        for (Map.Entry<Integer, Integer> item : order.entrySet()) {
            if (!MENU.containsKey(item.getKey()) || item.getValue() < 1 || item.getValue() > MAX_QTY) {
                return false;
            }
        }
        return true;
    }
}

