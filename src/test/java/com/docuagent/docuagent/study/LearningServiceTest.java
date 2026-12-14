package com.docuagent.docuagent.study;

import com.docuagent.docuagent.ai.*;
import com.docuagent.docuagent.common.CodeEnum;
import com.docuagent.docuagent.dto.StudyRequests.*;
import com.docuagent.docuagent.entity.*;
import com.docuagent.docuagent.exception.BizException;
import com.docuagent.docuagent.mapper.*;
import com.docuagent.docuagent.service.RetrievalService;
import com.docuagent.docuagent.service.impl.LearningServiceImpl;
import com.docuagent.docuagent.vo.RetrievalCandidate;
import com.docuagent.docuagent.vo.RetrievalHitVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.assertj.core.api.Assertions.*;

class LearningServiceTest {
    private final QuestionMapper questions = mock(QuestionMapper.class);
    private final AnswerRecordMapper answers = mock(AnswerRecordMapper.class);
    private final WrongQuestionMapper wrong = mock(WrongQuestionMapper.class);
    private final CourseMapper courses = mock(CourseMapper.class);
    private final ChunkMapper chunks = mock(ChunkMapper.class);
    private final RetrievalService retrieval = mock(RetrievalService.class);
    private final StudyModel model = mock(StudyModel.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final LearningServiceImpl service =
            new LearningServiceImpl(
                    questions,
                    answers,
                    wrong,
                    courses,
                    chunks,
                    retrieval,
                    model,
                    new StudyOutputValidator(mapper),
                    mapper,
                    transactions);

    @Test
    void generateRequestAcceptsOmittedOrExplicitSingleChoiceType() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var requestValidator = factory.getValidator();
            assertThat(requestValidator.validate(new Generate(1L, 3, null, "编译原理"))).isEmpty();
            assertThat(requestValidator.validate(new Generate(1L, 3, "single_choice", "编译原理"))).isEmpty();
            for (String type : List.of("mixed", "unsupported")) {
                assertThat(requestValidator.validate(new Generate(1L, 3, type, "编译原理"))).hasSize(1);
            }
        }
    }

    @Test
    void generatesThreeSourceBackedChoicesWithOneModelCall() throws Exception {
        stubCompilerSources();
        when(model.json(anyString(), any(), anyInt())).thenReturn(mapper.readTree("[\"A2\",\"A0\",\"A1\"]"));
        when(chunks.selectRetrievable(1L, 20001)).thenReturn(List.of(
                new RetrievalCandidate(2763L, 1L, 1L, "词法分析", "原文"),
                new RetrievalCandidate(2766L, 1L, 1L, "编译器", "原文")));
        when(questions.insert(any(Question.class))).thenReturn(1);
        when(transactions.execute(any()))
                .thenAnswer(call -> ((TransactionCallback<?>) call.getArgument(0)).doInTransaction(null));

        var result = service.generate(new Generate(1L, 3, null, "编译原理"));

        assertThat(result).hasSize(3).allSatisfy(question -> {
            assertThat(question.type()).isEqualTo("single_choice");
            assertThat(question.options()).hasSize(2);
        });
        assertThat(result).extracting(question -> question.sourceChunkId()).containsExactly(2766L, 2763L, 2763L);
        verify(model).json(anyString(), any(), anyInt());
        verify(questions, times(3)).insert(any(Question.class));
    }

    @Test
    void malformedModelSelectionFailsBeforeStartingATransaction() throws Exception {
        stubCompilerSources();
        when(model.json(anyString(), any(), anyInt())).thenReturn(mapper.readTree("{\"assertionId\":\"A0\"}"));

        assertThatThrownBy(() -> service.generate(new Generate(1L, 1, null, "编译原理")))
                .isInstanceOfSatisfying(BizException.class,
                        error -> assertThat(error.getCode()).isEqualTo(CodeEnum.MODEL_OUTPUT_INVALID.getCode()));
        verifyNoInteractions(questions, transactions);
    }

    @Test
    void insufficientStatementsFailBeforeCallingTheModel() {
        stubCompilerSources();

        assertThatThrownBy(() -> service.generate(new Generate(1L, 4, null, "编译原理")))
                .isInstanceOfSatisfying(BizException.class,
                        error -> assertThat(error.getCode()).isEqualTo(CodeEnum.INSUFFICIENT_QUESTION_MATERIAL.getCode()));
        verifyNoInteractions(model, questions, transactions);
    }

    @Test
    void sourceDeletedBeforeSavingPreventsTheEntireBatchFromBeingWritten() throws Exception {
        stubCompilerSources();
        when(model.json(anyString(), any(), anyInt())).thenReturn(mapper.readTree("[\"A0\",\"A2\"]"));
        when(chunks.selectRetrievable(1L, 20001))
                .thenReturn(List.of(new RetrievalCandidate(2763L, 1L, 1L, "词法分析", "原文")));
        when(transactions.execute(any()))
                .thenAnswer(call -> ((TransactionCallback<?>) call.getArgument(0)).doInTransaction(null));

        assertThatThrownBy(() -> service.generate(new Generate(1L, 2, null, "编译原理")))
                .isInstanceOfSatisfying(BizException.class,
                        error -> assertThat(error.getCode()).isEqualTo(CodeEnum.NO_COURSE_MATERIAL.getCode()));
        verifyNoInteractions(questions);
    }

    private void stubCompilerSources() {
        when(courses.selectById(1L)).thenReturn(new Course());
        when(retrieval.search(eq("编译原理"), eq(1L), eq("both"), eq(true), eq(10)))
                .thenReturn(List.of(
                        new RetrievalHitVO(2763L, 1L, "词法分析", 0.9,
                                "• 词法分析器读入字符流，输出词法单元序列\n• 每个词法单元由词法单元名和属性值组成"),
                        new RetrievalHitVO(2766L, 1L, "编译器", 0.8,
                                "• 编译器将源语言程序翻译成目标语言程序")));
    }

    @Test
    void replayReturnsOriginalResultWithoutCallingModelOrIncrementingWrongCount() {
        AnswerRecord row = new AnswerRecord();
        row.setId(10L);
        row.setQuestionId(2L);
        row.setUserAnswer("B");
        row.setDurationMs(20);
        row.setRequestId("same-request");
        row.setScore(BigDecimal.ZERO);
        row.setMaxScore(BigDecimal.TEN);
        row.setIsCorrect(0);
        row.setComment("错误");
        row.setHitPoints("[]");
        row.setMissedPoints("[\"要点\"]");
        when(answers.selectOne(any())).thenReturn(row);
        var result = service.submit(new Submit(2L, "B", 20, "same-request"));
        assertThat(result.answerRecordId()).isEqualTo(10L);
        verifyNoInteractions(model, wrong, transactions, questions);
        assertThatThrownBy(() -> service.submit(new Submit(2L, "A", 20, "same-request")))
                .isInstanceOf(BizException.class);
    }

    @Test
    void freshChoiceSubmissionNeverCallsModelAndUpdatesWrongCountInTransaction() {
        Question q = new Question();
        q.setId(2L);
        q.setCourseId(1L);
        q.setType("single_choice");
        q.setAnswer("A");
        q.setKeyPoints("[\"要点\"]");
        when(questions.selectById(2L)).thenReturn(q);
        when(questions.lockQuestion(2L)).thenReturn(q);
        when(courses.selectById(1L)).thenReturn(new Course());
        when(answers.insert(any(AnswerRecord.class)))
                .thenAnswer(
                        i -> {
                            ((AnswerRecord) i.getArgument(0)).setId(99L);
                            return 1;
                        });
        when(transactions.execute(any()))
                .thenAnswer(i -> ((TransactionCallback<?>) i.getArgument(0)).doInTransaction(null));
        var result = service.submit(new Submit(2L, "B", 100, "fresh-choice"));
        assertThat(result.score()).isEqualByComparingTo("0.00");
        assertThat(result.missedPoints()).containsExactly("要点");
        var correct = service.submit(new Submit(2L, " a ", 100, "correct-choice"));
        assertThat(correct.score()).isEqualByComparingTo("10.00");
        assertThat(correct.hitPoints()).containsExactly("要点");
        verifyNoInteractions(model);
        verify(wrong).addAutomatic(2L);
    }

    @Test
    void unsupportedQuestionTypeCannotBeSubmitted() {
        Question question = new Question();
        question.setId(2L);
        question.setCourseId(1L);
        question.setType("unsupported");
        when(questions.selectById(2L)).thenReturn(question);

        assertThatThrownBy(() -> service.submit(new Submit(2L, "A", 100, "unsupported-question")))
                .isInstanceOfSatisfying(BizException.class,
                        error -> assertThat(error.getCode()).isEqualTo(CodeEnum.QUESTION_NOT_FOUND.getCode()));
        verify(answers, never()).insert(any(AnswerRecord.class));
        verifyNoInteractions(model, transactions, wrong);
    }

    @Test
    void manualCollectionMustNotUseAutomaticCounter() {
        Question question = new Question();
        question.setId(2L);
        question.setCourseId(1L);
        question.setType("single_choice");
        when(questions.selectById(2L)).thenReturn(question);
        when(courses.selectById(1L)).thenReturn(new Course());
        service.saveManual(1L, 2L);
        verify(wrong).saveManual(2L);
        verify(wrong, never()).addAutomatic(anyLong());
        assertThatThrownBy(() -> service.saveManual(3L, 2L)).isInstanceOf(BizException.class);
    }
}
