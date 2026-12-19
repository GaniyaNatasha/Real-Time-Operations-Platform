package com.appscrip.opsplatform.rule;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RuleRepository extends JpaRepository<Rule, Long> {
    List<Rule> findByEnabledTrueAndTargetEventType(String targetEventType);
    List<Rule> findByEnabledTrue();
}