package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import java.util.*;

/** The same terminal scores and award policy feed RollBoard slots and permanent archives. */
public final class RollcallSnapshotBuilder {
    private RollcallSnapshotBuilder() {}

    @SuppressWarnings("unchecked")
    public static RollcallDataAssembler.AssembleResult assemble(RollcallDataAssembler assembler,
            ScoreboardService scoreboard, String content, Contest contest) {
        var result = assembler.assemble(content, contest.getName());
        Map<String, Object> data = result.data();
        List<RollcallDataAssembler.TeamFinalScore> ranking = RollcallDataAssembler.computeFinalRanking(data);
        List<Map<String, Object>> rows = new ArrayList<>(ranking.size());
        Set<String> groupNames = new LinkedHashSet<>();
        Set<String> officialGroupNames = new LinkedHashSet<>();
        int officialRank = 0;
        for (int i = 0; i < ranking.size(); i++) {
            var score = ranking.get(i);
            String group = score.group() == null ? "" : score.group().trim();
            if (!group.isBlank()) {
                groupNames.add(group);
                if (!score.starred()) {
                    officialGroupNames.add(group);
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("team_id", score.teamId());
            row.put("rank", score.starred() ? 0 : ++officialRank);
            row.put("num_solved", score.solved());
            row.put("group", group);
            row.put("starred", score.starred());
            rows.add(row);
        }

        Map<String, Object> effectiveMedalConfig = MedalPolicy.resolveEffectiveConfig(
                contest.getMedalConfig(), officialGroupNames);
        boolean grouped = effectiveMedalConfig.get("groups") instanceof Map<?, ?> groups && !groups.isEmpty();
        if (grouped) {
            for (var score : ranking) {
                String group = score.group() == null ? "" : score.group().trim();
                if (!score.starred() && score.solved() > 0 && group.isBlank()) {
                    throw ApiException.conflict("分组奖项需要队伍组别；此缓存缺少组别，请重新抓取完整比赛数据");
                }
            }
        }

        Map<String, Object> medalsByTeam = new LinkedHashMap<>();
        int goldCount = 0, silverCount = 0, bronzeCount = 0;
        for (var row : scoreboard.calculateMedals(rows, effectiveMedalConfig)) {
            String tid = String.valueOf(row.get("team_id"));
            Object medal = row.get("medal");
            medalsByTeam.put(tid, medal);
            if ("gold".equals(medal)) goldCount++;
            else if ("silver".equals(medal)) silverCount++;
            else if ("bronze".equals(medal)) bronzeCount++;
        }

        Map<String, Object> meta = data.get("meta") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : new LinkedHashMap<>();
        meta.put("medals", new LinkedHashMap<>(Map.of(
                "gold", goldCount,
                "silver", silverCount,
                "bronze", bronzeCount)));
        meta.put("medalsByTeam", medalsByTeam);
        meta.put("groups", new ArrayList<>(groupNames));
        meta.put("awardPolicyVersion", 2);
        meta.put("medalConfig", effectiveMedalConfig);
        data.put("meta", meta);
        return result;
    }
}
