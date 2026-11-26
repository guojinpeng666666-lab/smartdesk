package com.smartdesk.config;

import com.smartdesk.model.TicketPriority;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 工单 SLA 规则配置（按优先级配置首响分钟数与解决分钟数，不写死在业务代码中）。
 */
@ConfigurationProperties(prefix = "smartdesk.sla")
public class SlaProperties {

    public static class Rule {
        private long responseMinutes;
        private long resolveMinutes;

        public long getResponseMinutes() {
            return responseMinutes;
        }

        public void setResponseMinutes(long responseMinutes) {
            this.responseMinutes = responseMinutes;
        }

        public long getResolveMinutes() {
            return resolveMinutes;
        }

        public void setResolveMinutes(long resolveMinutes) {
            this.resolveMinutes = resolveMinutes;
        }
    }

    private Map<TicketPriority, Rule> rules = new EnumMap<>(TicketPriority.class);

    public Map<TicketPriority, Rule> getRules() {
        return rules;
    }

    public void setRules(Map<TicketPriority, Rule> rules) {
        this.rules = rules != null ? new EnumMap<>(rules) : new EnumMap<>(TicketPriority.class);
    }

    public Rule requireRule(TicketPriority priority) {
        Rule rule = rules.get(priority);
        if (rule == null || rule.getResponseMinutes() <= 0 || rule.getResolveMinutes() <= 0) {
            throw new IllegalStateException("未配置合法的 SLA 规则: priority=" + priority);
        }
        return rule;
    }
}
