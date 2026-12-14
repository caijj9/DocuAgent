package com.docuagent.docuagent.service;

import com.docuagent.docuagent.vo.RetrievalHitVO;
import java.util.List;

/** 检索入口，支持向量检索、关键词检索和 RRF 融合。 */
public interface RetrievalService {
    List<RetrievalHitVO> search(
            String query, Long courseId, String mode, boolean fusion, Integer topK);
}
