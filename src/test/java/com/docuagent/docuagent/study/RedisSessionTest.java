package com.docuagent.docuagent.study;

import com.docuagent.docuagent.service.SessionService;
import com.docuagent.docuagent.exception.BizException;
import com.docuagent.docuagent.common.CodeEnum;
import com.docuagent.docuagent.entity.Course;
import com.docuagent.docuagent.mapper.CourseMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;

/** 使用独立随机会话验证真实Redis窗口、删除、并发锁，不调用模型。 */
@SpringBootTest
class RedisSessionTest {
    @Autowired SessionService sessions;
    @MockitoBean CourseMapper courses;

    @Test
    void onlySixSuccessfulTurnsShouldRemainAndAnotherRequestMustNotStealLock() {
        var created = sessions.create(null);
        String id = created.sessionId();
        try {
            for (int i = 0; i < 8; i++) {
                var context = sessions.open(id, null);
                try {
                    sessions.complete(context, "q" + i, "a" + i);
                } finally {
                    sessions.close(context);
                }
            }
            var context = sessions.open(id, null);
            try {
                assertThat(context.turns()).hasSize(6);
                assertThat(context.turns().get(0).user()).isEqualTo("q2");
                assertThatThrownBy(() -> sessions.open(id, null)).isInstanceOf(BizException.class);
                sessions.complete(context, "q8", "a8");
            } finally {
                sessions.close(context);
            }
            assertThatThrownBy(() -> sessions.open(id, 1L)).isInstanceOf(BizException.class);
            assertThat(sessions.list()).anyMatch(s -> s.sessionId().equals(id));
        } finally {
            sessions.delete(id);
        }
        assertThatThrownBy(() -> sessions.open(id, null)).isInstanceOf(BizException.class);
    }

    @Test
    void courseListAndHistoryShouldOnlyExposeTheSelectedCourse() {
        when(courses.selectById(3L)).thenReturn(new Course());
        when(courses.selectById(5L)).thenReturn(new Course());
        String id = sessions.create(3L).sessionId();
        String other = sessions.create(5L).sessionId();
        try {
            assertThat(sessions.list(3L))
                    .anyMatch(session -> id.equals(session.sessionId()))
                    .noneMatch(session -> other.equals(session.sessionId()));
            assertThat(sessions.history(id, 3L)).isEmpty();
            assertThatThrownBy(() -> sessions.history(id, 5L))
                    .isInstanceOfSatisfying(
                            BizException.class,
                            error -> assertThat(error.getCode())
                                    .isEqualTo(CodeEnum.SESSION_COURSE_MISMATCH.getCode()));
            var context = sessions.open(id, 3L);
            try {
                sessions.complete(context, "词法分析器输出什么？", "词法单元序列。");
                assertThat(sessions.history(id, 3L))
                        .containsExactly(new SessionService.Turn("词法分析器输出什么？", "词法单元序列。"));
                assertThatThrownBy(() -> sessions.open(id, 3L))
                        .isInstanceOfSatisfying(
                                BizException.class,
                                error -> assertThat(error.getCode())
                                        .isEqualTo(CodeEnum.SESSION_BUSY.getCode()));
            } finally {
                sessions.close(context);
            }
        } finally {
            sessions.delete(id);
            sessions.delete(other);
        }
        assertThatThrownBy(() -> sessions.history(id, 3L))
                .isInstanceOfSatisfying(
                        BizException.class,
                        error -> assertThat(error.getCode())
                                .isEqualTo(CodeEnum.SESSION_NOT_FOUND.getCode()));
    }
}
