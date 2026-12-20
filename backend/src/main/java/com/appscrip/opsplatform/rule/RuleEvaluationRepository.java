package com.appscrip.opsplatform.rule;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RuleEvaluationRepository extends JpaRepository<RuleEvaluation, Long> {
    List<RuleEvaluation> findByDeviceIdOrderByEvaluatedAtDesc(Long deviceId);
    List<RuleEvaluation> findByRuleIdAndDeviceIdOrderByEvaluatedAtDesc(Long ruleId, Long deviceId);

    Optional<RuleEvaluation> findFirstByRuleIdAndDeviceIdOrderByEvaluatedAtDescIdDesc(Long ruleId, Long deviceId);

    List<RuleEvaluation> findByDeviceIdAndRuleId(Long deviceId, Long ruleId, Pageable pageable);

    List<RuleEvaluation> findByDeviceId(Long deviceId, Pageable pageable);

    List<RuleEvaluation> findByRuleId(Long ruleId, Pageable pageable);
}
