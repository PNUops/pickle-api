package kr.ac.pusan.pickle.notification;

import kr.ac.pusan.pickle.common.web.PageResponse;
import kr.ac.pusan.pickle.notification.dto.NotificationView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Read side of the inbox (contract {@code listNotifications}/{@code getUnreadNotificationCount}). */
@Service
public class NotificationQueryService {

    private final NotificationRepository notificationRepository;
    private final JdbcTemplate jdbc;
    private final NotificationAudience audience;

    public NotificationQueryService(NotificationRepository notificationRepository, JdbcTemplate jdbc,
            NotificationAudience audience) {
        this.notificationRepository = notificationRepository;
        this.jdbc = jdbc;
        this.audience = audience;
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public PageResponse<NotificationView> list(AuthenticatedUser actor, boolean unreadOnly, int page, int size) {
        String institutions = audience.financeInstitutions(actor);
        String where = "n.user_id=? and " + NotificationAudience.INBOX_ROW
                + (unreadOnly ? " and n.read_at is null" : "");
        long total = jdbc.queryForObject("select count(*) from notifications n where " + where,
                Long.class, actor.id(), institutions);
        var ids = jdbc.query("select n.id from notifications n where " + where
                + " order by n.created_at desc,n.id desc limit ? offset ?", (rs, n) -> rs.getLong(1),
                actor.id(), institutions, size, (long) page * size);
        Map<Long, Notification> loaded = notificationRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(Notification::getId, Function.identity()));
        return new PageResponse<>(ids.stream().map(loaded::get).map(NotificationView::from).toList(),
                page, size, total, (int) ((total + size - 1) / size));
    }

    @Transactional(readOnly = true)
    public long unreadCount(AuthenticatedUser actor) {
        return jdbc.queryForObject("select count(*) from notifications n where n.user_id=? "
                + "and n.read_at is null and " + NotificationAudience.INBOX_ROW,
                Long.class, actor.id(), audience.financeInstitutions(actor));
    }
}
