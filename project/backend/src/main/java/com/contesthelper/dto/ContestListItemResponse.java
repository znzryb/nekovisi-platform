package com.contesthelper.dto;

import com.contesthelper.model.Contest;
import com.contesthelper.model.RegistrationForm;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 比赛列表项 DTO（替代 ContestsController.listContests 返回的 Map<String, Object>）。
 *
 * Round 7 m2：列表端点瘦化为 DTO，与前端 types/contest.ts ContestListItem 完全对齐。
 *
 * 字段命名严格 snake_case 兼容前端。
 *
 * 2026-10-04：加 freeze_duration / duration。滚榜设置页要按状态分组选比赛，
 * 并当场标出「无封榜期」的比赛（没设冻结时长的比赛滚榜是空转，见
 * RollcallDataAssembler 的告警）。这两个字段本来就在已查出的 Contest 实体上，
 * 加进 DTO 不产生额外 SQL。
 */
@Data
public class ContestListItemResponse {
    private Long id;
    private String name;
    private String status;

    @JsonProperty("form_name")
    private String formName;

    @JsonProperty("registration_count")
    private Long registrationCount;

    @JsonProperty("created_at")
    private LocalDateTime createdAt;

    /** 比赛时长，如 "5:00:00" */
    private String duration;

    /** 封榜时长，如 "1:00:00"；空/0 = 无封榜期，滚榜无内容可揭晓 */
    @JsonProperty("freeze_duration")
    private String freezeDuration;

    @JsonProperty("form_id")
    private Long formId;

    @JsonProperty("oj_config_id")
    private Long ojConfigId;

    @JsonProperty("oj_contest_id")
    private String ojContestId;

    @JsonProperty("has_oj")
    private boolean hasOj;

    /** 静态工厂：纯字段映射 + 表单名（避免 N+1 必传 formName null） */
    public static ContestListItemResponse fromContest(Contest c, String formName, long registrationCount) {
        ContestListItemResponse r = new ContestListItemResponse();
        r.id = c.getId();
        r.name = c.getName();
        r.status = c.getStatus();
        r.formName = formName == null ? "" : formName;
        r.registrationCount = registrationCount;
        r.createdAt = c.getCreatedAt();
        r.duration = c.getDuration();
        r.freezeDuration = c.getFreezeDuration();
        r.formId = c.getFormId();
        r.ojConfigId = c.getOjConfigId();
        r.ojContestId = c.getOjContestId();
        r.hasOj = c.getOjConfigId() != null
                && c.getOjContestId() != null
                && !c.getOjContestId().isBlank();
        return r;
    }

    /** 默认构造（formName="" + count=0）—— 测试用 */
    public static ContestListItemResponse fromContestBare(Contest c) {
        return fromContest(c, "", 0L);
    }
}