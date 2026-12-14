package com.docuagent.docuagent.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.docuagent.docuagent.ai.*;
import com.docuagent.docuagent.common.CodeEnum;
import com.docuagent.docuagent.dto.StudyRequests.*;
import com.docuagent.docuagent.entity.*;
import com.docuagent.docuagent.exception.BizException;
import com.docuagent.docuagent.mapper.*;
import com.docuagent.docuagent.service.*;
import com.docuagent.docuagent.vo.StudyViews.*;
import com.docuagent.docuagent.vo.RetrievalHitVO;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.util.*;

/** 学习业务闭环；昂贵的模型调用在事务外，答题与错题累计在同一事务提交。 */
@Slf4j
@Service
public class LearningServiceImpl implements LearningService {
    @Override
    public QuestionView getQuestion(Long id) {
        return view(requireQuestion(id));
    }

    private final QuestionMapper questions;
    private final AnswerRecordMapper answers;
    private final WrongQuestionMapper wrong;
    private final CourseMapper courses;
    private final ChunkMapper chunks;
    private final RetrievalService retrieval;
    private final StudyModel model;
    private final StudyOutputValidator validator;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;

    public LearningServiceImpl(
            QuestionMapper questions,
            AnswerRecordMapper answers,
            WrongQuestionMapper wrong,
            CourseMapper courses,
            ChunkMapper chunks,
            RetrievalService retrieval,
            StudyModel model,
            StudyOutputValidator validator,
            ObjectMapper mapper,
            TransactionTemplate transactions) {
        this.questions = questions;
        this.answers = answers;
        this.wrong = wrong;
        this.courses = courses;
        this.chunks = chunks;
        this.retrieval = retrieval;
        this.model = model;
        this.validator = validator;
        this.mapper = mapper;
        this.transactions = transactions;
    }

    @Override
    public List<QuestionView> generate(Generate request) {
        requireCourse(request.courseId());
        String topic =
                request.keyword() == null || request.keyword().isBlank()
                        ? "本课程核心概念及定义"
                        : request.keyword().trim();
        List<RetrievalHitVO> sources =
                retrieval.search(topic, request.courseId(), "both", true, 10);
        if (sources.isEmpty()) {
            throw new BizException(CodeEnum.NO_COURSE_MATERIAL);
        }
        var assertions = StudyAssertions.from(sources);
        if (assertions.size() < request.count()) {
            throw new BizException(CodeEnum.INSUFFICIENT_QUESTION_MATERIAL);
        }
        JsonNode selected =
                model.json(
                        "根据topic从assertions选择count条能够独立成立、与主题相关的课件陈述。"
                                + "只返回JSON字符串数组，数组内填入选中的ID，每个ID只出现一次。例如：[\"A2\",\"A5\"]。",
                        Map.of("topic", topic, "count", request.count(), "assertions", assertions),
                        1000);
        List<Question> generated;
        try {
            generated = validator.choiceQuestions(selected, request.courseId(), request.count(), assertions);
        } catch (Exception exception) {
            log.warn("单选题素材校验失败，selected={}", selected);
            throw new BizException(CodeEnum.MODEL_OUTPUT_INVALID);
        }
        return transactions.execute(
                status -> {
                    requireCourse(request.courseId());
                    Set<Long> valid = new HashSet<>();
                    for (var candidate : chunks.selectRetrievable(request.courseId(), 20001)) {
                        valid.add(candidate.chunkId());
                    }
                    for (Question question : generated) {
                        if (!valid.contains(question.getSourceChunkId())) {
                            throw new BizException(CodeEnum.NO_COURSE_MATERIAL);
                        }
                    }
                    List<QuestionView> views = new ArrayList<>();
                    for (Question question : generated) {
                        if (questions.insert(question) != 1) {
                            throw new BizException(CodeEnum.MODEL_OUTPUT_INVALID);
                        }
                        views.add(view(question));
                    }
                    log.info("生成题目成功，courseId={} count={}", request.courseId(), views.size());
                    return views;
                });
    }

    @Override
    public AnswerView submit(Submit request) {
        AnswerRecord existing = findRequest(request.requestId());
        if (existing != null) {
            return replay(existing, request);
        }
        Question question = requireQuestion(request.questionId());
        boolean correct = question.getAnswer().equals(request.userAnswer().trim().toUpperCase(Locale.ROOT));
        BigDecimal maxScore = new BigDecimal("10.00");
        AnswerRecord record = new AnswerRecord();
        record.setQuestionId(question.getId());
        record.setUserAnswer(request.userAnswer());
        record.setScore(correct ? maxScore : new BigDecimal("0.00"));
        record.setMaxScore(maxScore);
        record.setIsCorrect(correct ? 1 : 0);
        record.setComment(correct ? "选项正确" : "选项错误，正确选项为" + question.getAnswer());
        record.setDurationMs(request.durationMs());
        record.setRequestId(request.requestId());
        List<String> points = readStrings(question.getKeyPoints());
        record.setHitPoints(json(correct ? points : List.of()));
        record.setMissedPoints(json(correct ? List.of() : points));
        log.info(
                "选择题本地判分，questionId={} requestId={} modelCalls=0",
                question.getId(),
                request.requestId());
        try {
            return transactions.execute(
                    status -> {
                        if (questions.lockQuestion(question.getId()) == null) {
                            throw new BizException(CodeEnum.QUESTION_NOT_FOUND);
                        }
                        requireCourse(question.getCourseId());
                        AnswerRecord duplicate = findRequest(request.requestId());
                        if (duplicate != null) {
                            return replay(duplicate, request);
                        }
                        if (answers.insert(record) != 1) {
                            throw new BizException(CodeEnum.MODEL_OUTPUT_INVALID);
                        }
                        if (record.getIsCorrect() == 0) {
                            wrong.addAutomatic(record.getQuestionId());
                        }
                        log.info(
                                "答题提交成功，questionId={} recordId={} requestId={} score={}",
                                question.getId(),
                                record.getId(),
                                request.requestId(),
                                record.getScore());
                        return answerView(record);
                    });
        } catch (DuplicateKeyException conflict) {
            // 不同题目并发使用同一requestId，由唯一索引兜底；获胜提交之外的事务完整回滚。
            AnswerRecord duplicate = findRequest(request.requestId());
            if (duplicate == null) {
                throw new BizException(CodeEnum.REQUEST_ID_CONFLICT);
            }
            return replay(duplicate, request);
        }
    }

    @Override
    public List<WrongView> wrongQuestions(Long courseId, int page, int size) {
        if (page < 1 || page > 10000 || size < 1 || size > 50) {
            throw new BizException(CodeEnum.INVALID_RETRIEVAL_REQUEST);
        }
        if (courseId != null) {
            requireCourse(courseId);
        }
        return wrong.list(courseId, (page - 1) * size, size);
    }

    @Override
    public List<AnswerHistory> history(Long courseId, int days) {
        requireCourse(courseId);
        if (days < 1 || days > 365) {
            throw new BizException(CodeEnum.INVALID_RETRIEVAL_REQUEST);
        }
        return answers.history(courseId, days);
    }

    @Override
    public String saveManual(Long courseId, Long questionId) {
        Question question = requireQuestion(questionId);
        if (courseId == null || !courseId.equals(question.getCourseId())) {
            throw new BizException(CodeEnum.TOOL_ACTION_NOT_ALLOWED);
        }
        wrong.saveManual(questionId);
        return "已收藏题目" + questionId + "，未增加答错次数";
    }

    private Question requireQuestion(Long id) {
        Question question = questions.selectById(id);
        if (question == null || !"single_choice".equals(question.getType())) {
            throw new BizException(CodeEnum.QUESTION_NOT_FOUND);
        }
        requireCourse(question.getCourseId());
        return question;
    }

    private void requireCourse(Long id) {
        if (id == null || courses.selectById(id) == null) {
            throw new BizException(CodeEnum.COURSE_NOT_FOUND);
        }
    }

    private AnswerRecord findRequest(String id) {
        return answers.selectOne(
                new LambdaQueryWrapper<AnswerRecord>().eq(AnswerRecord::getRequestId, id));
    }

    private AnswerView replay(AnswerRecord row, Submit request) {
        if (!Objects.equals(row.getQuestionId(), request.questionId())
                || !Objects.equals(row.getUserAnswer(), request.userAnswer())
                || !Objects.equals(row.getDurationMs(), request.durationMs())
                || !Objects.equals(row.getRequestId(), request.requestId())) {
            throw new BizException(CodeEnum.REQUEST_ID_CONFLICT);
        }
        return answerView(row);
    }

    private AnswerView answerView(AnswerRecord row) {
        return new AnswerView(
                row.getId(),
                row.getQuestionId(),
                row.getScore(),
                row.getMaxScore(),
                row.getIsCorrect() == 1,
                row.getComment(),
                readStrings(row.getHitPoints()),
                readStrings(row.getMissedPoints()));
    }

    private QuestionView view(Question row) {
        return new QuestionView(
                row.getId(),
                row.getCourseId(),
                row.getType(),
                row.getStem(),
                row.getOptions() == null ? List.of() : readStrings(row.getOptions()),
                10,
                row.getSourceChunkId());
    }

    private List<String> readStrings(String value) {
        try {
            return value == null
                    ? List.of()
                    : mapper.readValue(value, new TypeReference<List<String>>() {});
        } catch (Exception exception) {
            throw new BizException(CodeEnum.MODEL_OUTPUT_INVALID);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new BizException(CodeEnum.MODEL_OUTPUT_INVALID);
        }
    }
}
