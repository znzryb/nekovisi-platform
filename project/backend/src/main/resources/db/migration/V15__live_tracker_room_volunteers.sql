CREATE TABLE IF NOT EXISTS live_tracker_room_volunteers (
    id BIGSERIAL PRIMARY KEY,
    session_id BIGINT NOT NULL REFERENCES live_tracker_sessions(id) ON DELETE CASCADE,
    room_key VARCHAR(120) NOT NULL,
    volunteer_qq VARCHAR(64) NOT NULL,
    volunteer_name VARCHAR(120) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uq_live_tracker_room_vol UNIQUE (session_id, room_key, volunteer_qq)
);

CREATE INDEX IF NOT EXISTS idx_live_tracker_room_vol_session
    ON live_tracker_room_volunteers (session_id);

CREATE INDEX IF NOT EXISTS idx_live_tracker_room_vol_qq
    ON live_tracker_room_volunteers (session_id, volunteer_qq);

-- 存量会话兼容 1：将老默认 emoji_delivered_id ('9989') 迁移为 QQ 原生系统表情 '76'（👍 赞）
UPDATE live_tracker_sessions
SET bot_config = jsonb_set(bot_config, '{emoji_delivered_id}', '"76"'::jsonb, true)
WHERE bot_config IS NOT NULL
  AND jsonb_typeof(bot_config) = 'object'
  AND bot_config->>'emoji_delivered_id' = '9989';

-- 存量会话兼容 2：将老默认 replay_send_mode ('silent' 或缺失) 迁移为 'test_group_throttled'
UPDATE live_tracker_sessions
SET bot_config = jsonb_set(bot_config, '{replay_send_mode}', '"test_group_throttled"'::jsonb, true)
WHERE bot_config IS NOT NULL
  AND jsonb_typeof(bot_config) = 'object'
  AND (
      NOT (bot_config ? 'replay_send_mode')
      OR bot_config->>'replay_send_mode' IS NULL
      OR bot_config->>'replay_send_mode' = ''
      OR bot_config->>'replay_send_mode' = 'silent'
  );

-- 存量会话兼容 3：将 rules_config 中 milestone 规则的 notify_enabled = false（或缺失）迁移为 true
UPDATE live_tracker_sessions
SET rules_config = (
    SELECT COALESCE(
        jsonb_agg(
            CASE
                WHEN jsonb_typeof(elem) = 'object'
                     AND elem->>'type' = 'milestone'
                     AND (elem->>'notify_enabled' = 'false' OR NOT (elem ? 'notify_enabled'))
                THEN jsonb_set(elem, '{notify_enabled}', 'true'::jsonb, true)
                ELSE elem
            END
            ORDER BY ord
        ),
        '[]'::jsonb
    )
    FROM jsonb_array_elements(rules_config) WITH ORDINALITY AS t(elem, ord)
)
WHERE rules_config IS NOT NULL
  AND jsonb_typeof(rules_config) = 'array'
  AND EXISTS (
      SELECT 1
      FROM jsonb_array_elements(rules_config) AS e
      WHERE jsonb_typeof(e) = 'object'
        AND e->>'type' = 'milestone'
        AND (e->>'notify_enabled' = 'false' OR NOT (e ? 'notify_enabled'))
  );
