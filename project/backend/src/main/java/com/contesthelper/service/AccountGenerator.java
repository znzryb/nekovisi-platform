package com.contesthelper.service;

import com.contesthelper.model.Account;
import com.contesthelper.model.AccountBatch;
import com.contesthelper.model.Registration;
import com.contesthelper.repository.AccountRepository;
import com.contesthelper.repository.RegistrationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 账号生成服务 — 对应 services/account_generator.py。
 */
@Service
public class AccountGenerator {

    // 严格防误读安全字符集（面向线下纸条/屏幕人工抄录）：
    // - 排除数字与字母易混组：0/O/o/Q、1/I/i/l/L/j/J、2/Z/z、5/S/s、6/b/G、8/B、9/g/q
    // - 排除形似字母组：u/U/v/V/w/W，以及易形成 "rn" 酷似 "m" 的 r/R
    // - 排除大小写字形一致/相近字母：c/C、k/K、p/P、s/S、u/U、v/V、w/W、x/X、y/Y、z/Z
    // 保留 8 小写 + 8 大写 + 8 数字 = 24 字符，每组大小写字形差异显著，10 位密码熵 ≈ 45.8 bits
    static final String SAFE_LOWERCASE = "adefhmnt";
    static final String SAFE_UPPERCASE = "ADEFHMNT";
    static final String SAFE_DIGITS = "23456789";
    static final String SAFE_CHARSET = SAFE_LOWERCASE + SAFE_UPPERCASE + SAFE_DIGITS;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AccountRepository accounts;
    private final RegistrationRepository registrations;

    public AccountGenerator(AccountRepository accounts, RegistrationRepository registrations) {
        this.accounts = accounts;
        this.registrations = registrations;
    }

    /** 生成安全随机密码，确保至少含 1 小写 + 1 大写 + 1 数字 — 对应 generate_password */
    public static String generatePassword(int length) {
        int len = Math.max(length, 3);
        List<Character> chars = new ArrayList<>();
        chars.add(SAFE_LOWERCASE.charAt(RANDOM.nextInt(SAFE_LOWERCASE.length())));
        chars.add(SAFE_UPPERCASE.charAt(RANDOM.nextInt(SAFE_UPPERCASE.length())));
        chars.add(SAFE_DIGITS.charAt(RANDOM.nextInt(SAFE_DIGITS.length())));
        for (int i = 3; i < len; i++) {
            chars.add(SAFE_CHARSET.charAt(RANDOM.nextInt(SAFE_CHARSET.length())));
        }
        // Fisher-Yates shuffle
        for (int i = chars.size() - 1; i > 0; i--) {
            int j = RANDOM.nextInt(i + 1);
            char tmp = chars.get(i);
            chars.set(i, chars.get(j));
            chars.set(j, tmp);
        }
        StringBuilder sb = new StringBuilder();
        for (char c : chars) {
            sb.append(c);
        }
        return sb.toString();
    }

    /** 生成用户名: prefix + 序号 + 随机后缀 — 对应 generate_username */
    public static String generateUsername(String prefix, int index, int suffixLen) {
        String suffixCharset = SAFE_LOWERCASE + SAFE_DIGITS;
        StringBuilder suffix = new StringBuilder();
        for (int i = 0; i < suffixLen; i++) {
            suffix.append(suffixCharset.charAt(RANDOM.nextInt(suffixCharset.length())));
        }
        return prefix + String.format("%03d", index) + suffix;
    }

    /** 获取未分配账号的报名记录（增量生成用）— 对应 get_unassigned_registrations */
    public List<Registration> getUnassignedRegistrations(Long formId, Long batchId) {
        return SeatAssignmentService.filterExcluded(
                registrations.findByFormIdOrderByIdAsc(formId),
                accounts.findNonAbandonedRegistrationIdsByBatchId(batchId));
    }

    /** 为每个 registration 生成 username + password — 对应 generate_accounts_for_batch */
    @Transactional
    public List<Account> generateAccountsForBatch(AccountBatch batch, List<Registration> regs) {
        long existingCount = accounts.countByBatchId(batch.getId());
        List<Account> generated = new ArrayList<>();
        int i = 1;
        for (Registration reg : regs) {
            long idx = existingCount + i;
            String displayName = "";
            if (reg.getData() != null && !reg.getData().isEmpty()) {
                displayName = String.valueOf(reg.getData().values().iterator().next());
            }
            Account acc = new Account();
            acc.setBatchId(batch.getId());
            acc.setRegistrationId(reg.getId());
            acc.setUsername(generateUsername(batch.getPrefix(), (int) idx, 3));
            acc.setPassword(generatePassword(batch.getPasswordLength()));
            acc.setDisplayName(displayName);
            acc.setStatus("pending");
            // created_at / updated_at 在 DB 里是 NOT NULL，必须显式赋值。
            // 漏赋值时 Hibernate 不报错，直到 flush 才抛
            // DataIntegrityViolationException("null value in column created_at ...
            // violates not-null constraint") → 被兜成 HTTP 500。
            // 本项目**没有 @EnableJpaAuditing**，所以每个实体都得自己设。
            //
            // 走的是 POST /api/accounts/generate（按 form_id + prefix 生成），
            // 不是 POST /api/contests/{id}/generate-accounts（后者在
            // ContestAccountService 里已挡掉归档态，且本来就设了 createdAt）。
            acc.setCreatedAt(LocalDateTime.now());
            acc.setUpdatedAt(LocalDateTime.now());
            generated.add(accounts.save(acc));
            i++;
        }
        return generated;
    }
}
