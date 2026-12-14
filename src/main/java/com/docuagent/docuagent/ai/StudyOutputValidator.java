package com.docuagent.docuagent.ai;

import com.docuagent.docuagent.entity.Question;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** 模型输出先校验后使用，所有题目校验完成前不允许写数据库。 */
@Component
public class StudyOutputValidator {
    private final ObjectMapper mapper;

    public StudyOutputValidator(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<Question> choiceQuestions(
            JsonNode root, Long courseId, int count, Map<String, StudyAssertions.Assertion> assertions)
            throws JsonProcessingException {
        List<Question> result = new ArrayList<>();
        for (String id : strings(root, count, count, 20)) {
            var assertion = assertions.get(id);
            if (assertion == null) {
                throw new IllegalArgumentException("课件陈述ID不存在");
            }

            boolean positive = ThreadLocalRandom.current().nextBoolean();
            boolean correctFirst = ThreadLocalRandom.current().nextBoolean();
            String correct = positive ? "正确" : "错误";
            String incorrect = positive ? "错误" : "正确";
            Question question = new Question();
            question.setCourseId(courseId);
            question.setType("single_choice");
            question.setStem(
                    "根据课件判断："
                            + (positive ? "“" + assertion.text() + "”" : "并非“" + assertion.text() + "”")
                            + "。该说法是否正确？");
            question.setOptions(
                    mapper.writeValueAsString(
                            correctFirst
                                    ? List.of("A. " + correct, "B. " + incorrect)
                                    : List.of("A. " + incorrect, "B. " + correct)));
            question.setAnswer(correctFirst ? "A" : "B");
            question.setKeyPoints(mapper.writeValueAsString(List.of(assertion.text())));
            question.setSourceChunkId(assertion.chunkId());
            result.add(question);
        }
        return result;
    }

    public static String text(JsonNode node, String name, int max) {
        JsonNode value = node.get(name);
        if (value == null
                || !value.isTextual()
                || value.textValue().isBlank()
                || value.textValue().length() > max) {
            throw new IllegalArgumentException("字段无效：" + name);
        }
        return value.textValue().trim();
    }

    private static List<String> strings(JsonNode node, int min, int max, int length) {
        if (node == null || !node.isArray() || node.size() < min || node.size() > max) {
            throw new IllegalArgumentException("数组数量错误");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode value : node) {
            if (!value.isTextual()
                    || value.textValue().isBlank()
                    || value.textValue().length() > length
                    || result.contains(value.textValue().trim())) {
                throw new IllegalArgumentException("数组内容错误");
            }
            result.add(value.textValue().trim());
        }
        return result;
    }
}
