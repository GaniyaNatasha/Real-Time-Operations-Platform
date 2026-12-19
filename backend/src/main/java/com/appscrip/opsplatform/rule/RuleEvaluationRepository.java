package com.appscrip.opsplatform.rule;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RuleEvaluationRepository extends JpaRepository<RuleEvaluation, Long> {
    List<RuleEvaluation> findByDeviceIdOrderByEvaluatedAtDesc(Long deviceId);
    List<RuleEvaluation> findByRuleIdAndDeviceIdOrderByEvaluatedAtDesc(Long ruleId, Long deviceId);
}
