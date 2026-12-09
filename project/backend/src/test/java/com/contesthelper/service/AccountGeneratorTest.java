package com.contesthelper.service;

import com.contesthelper.model.Account;
import com.contesthelper.model.AccountBatch;
import com.contesthelper.model.Registration;
import com.contesthelper.repository.AccountRepository;
import com.contesthelper.repository.RegistrationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 独立防误读字符集与账号/密码生成契约测试。
 */
class AccountGeneratorTest {

    // 全部明确禁用的易混淆 / 形似 / 连写 / 大小写同形字符（38 个 ASCII 字母数字）
    static final String FORBIDDEN_DIGITS = "01";
    static final String FORBIDDEN_LOWERCASE = "bcgijklopqrsuvwxyz";
    static final String FORBIDDEN_UPPERCASE = "BCGIJKLOPQRSUVWXYZ";
    static final String FORBIDDEN_CHARS = FORBIDDEN_DIGITS + FORBIDDEN_LOWERCASE + FORBIDDEN_UPPERCASE;

    // 需求文档列出的全部易混字符组：每组在安全字符集中最多只能保留 1 个代表（其中 0/1/u/v/w/r 组应为 0 个）
    private static final List<String> ZERO_TOLERANCE_GROUPS = List.of(
            "0OoQ",       // 数字 0 与 O/o/Q
            "1IilLjJ",    // 数字 1 与 I/i/l/L/j/J
            "uUvVwW",     // 形似字母 u/v/w
            "rR",         // 易连写成 m（"rn"）
            "cCkKpPsSuUvVwWxXyYzZ" // 打印纸条上大小写字形几乎一致的字母
    );

    private static final Map<String, Character> DIGIT_ONLY_CONFUSABLE_GROUPS = Map.of(
            "2Zz", '2',
            "5Ss", '5',
            "6bG", '6',
            "8B", '8',
            "9gq", '9'
    );

    /**
     * 供同包测试复用的强断言：校验密码满足长度、三类字符构成与严格无歧义字符集不变量。
     */
    static void assertUnambiguousPassword(String password, int expectedLength) {
        assertNotNull(password, "密码不得为 null");
        assertEquals(expectedLength, password.length(),
                "密码长度不符，实际密码=" + password);

        boolean hasSafeLower = false;
        boolean hasSafeUpper = false;
        boolean hasSafeDigit = false;

        for (int i = 0; i < password.length(); i++) {
            char ch = password.charAt(i);
            assertEquals(-1, FORBIDDEN_CHARS.indexOf(ch),
                    "密码包含禁用易混淆字符 '" + ch + "'，password=" + password);
            assertTrue(AccountGenerator.SAFE_CHARSET.indexOf(ch) >= 0,
                    "密码包含非安全字符集字符 '" + ch + "'，password=" + password);

            if (AccountGenerator.SAFE_LOWERCASE.indexOf(ch) >= 0) {
                hasSafeLower = true;
            } else if (AccountGenerator.SAFE_UPPERCASE.indexOf(ch) >= 0) {
                hasSafeUpper = true;
            } else if (AccountGenerator.SAFE_DIGITS.indexOf(ch) >= 0) {
                hasSafeDigit = true;
            }
        }

        assertTrue(hasSafeLower, "密码缺少安全小写字母: " + password);
        assertTrue(hasSafeUpper, "密码缺少安全大写字母: " + password);
        assertTrue(hasSafeDigit, "密码缺少安全数字: " + password);
        assertFalse(password.contains("rn"), "密码不得包含易误读连写 \"rn\": " + password);
        assertFalse(password.toLowerCase(Locale.ROOT).contains("rn"),
                "密码不得包含大小写无关的 \"rn\": " + password);
    }

    /**
     * 供同包测试复用的强断言：校验用户名随机后缀仅由安全小写字母+安全数字构成且零禁用字符。
     */
    static void assertUnambiguousSuffix(String suffix, int expectedLength) {
        assertNotNull(suffix, "后缀不得为 null");
        assertEquals(expectedLength, suffix.length(),
                "后缀长度不符，实际后缀=" + suffix);

        String allowedSuffixCharset = AccountGenerator.SAFE_LOWERCASE + AccountGenerator.SAFE_DIGITS;
        for (int i = 0; i < suffix.length(); i++) {
            char ch = suffix.charAt(i);
            assertEquals(-1, FORBIDDEN_CHARS.indexOf(ch),
                    "用户名后缀包含禁用易混淆字符 '" + ch + "'，suffix=" + suffix);
            assertTrue(allowedSuffixCharset.indexOf(ch) >= 0,
                    "用户名后缀只能包含安全小写字母或安全数字，实际字符='" + ch + "'，suffix=" + suffix);
        }
        assertFalse(suffix.contains("rn"), "用户名后缀不得包含 \"rn\": " + suffix);
    }

    private static Set<Character> toCharSet(String s) {
        Set<Character> set = new HashSet<>();
        for (int i = 0; i < s.length(); i++) {
            set.add(s.charAt(i));
        }
        return set;
    }

    @Test
    @DisplayName("安全字符集结构校验：零禁用字符、易混组互斥、大小写字形两两可区分且无重复")
    void safeCharsetDefinitionsExcludeAllAmbiguousAndSameShapeCharacters() {
        Set<Character> lower = toCharSet(AccountGenerator.SAFE_LOWERCASE);
        Set<Character> upper = toCharSet(AccountGenerator.SAFE_UPPERCASE);
        Set<Character> digits = toCharSet(AccountGenerator.SAFE_DIGITS);
        Set<Character> allSafe = toCharSet(AccountGenerator.SAFE_CHARSET);
        Set<Character> forbidden = toCharSet(FORBIDDEN_CHARS);

        // 1. 各子集自身无重复且两两互斥
        assertEquals(AccountGenerator.SAFE_LOWERCASE.length(), lower.size(), "SAFE_LOWERCASE 不得有重复字符");
        assertEquals(AccountGenerator.SAFE_UPPERCASE.length(), upper.size(), "SAFE_UPPERCASE 不得有重复字符");
        assertEquals(AccountGenerator.SAFE_DIGITS.length(), digits.size(), "SAFE_DIGITS 不得有重复字符");
        assertTrue(lower.stream().noneMatch(upper::contains), "大小写集合必须互斥");
        assertTrue(lower.stream().noneMatch(digits::contains), "小写与数字集合必须互斥");
        assertTrue(upper.stream().noneMatch(digits::contains), "大写与数字集合必须互斥");
        assertEquals(lower.size() + upper.size() + digits.size(), allSafe.size(),
                "SAFE_CHARSET 必须等于三个子集的无重复并集");

        // 2. 大小写严格一一对应，且仅包含 ASCII 字母 / 数字
        assertEquals(AccountGenerator.SAFE_LOWERCASE.toUpperCase(Locale.ROOT), AccountGenerator.SAFE_UPPERCASE,
                "安全大小写字母应严格成对且每对字形可区分");
        assertTrue(lower.stream().allMatch(ch -> ch >= 'a' && ch <= 'z'));
        assertTrue(upper.stream().allMatch(ch -> ch >= 'A' && ch <= 'Z'));
        assertTrue(digits.stream().allMatch(ch -> ch >= '0' && ch <= '9'));

        // 3. 逐一枚举断言 38 个禁用字符完全不存在于 SAFE_CHARSET
        for (char bad : FORBIDDEN_CHARS.toCharArray()) {
            assertFalse(allSafe.contains(bad), "SAFE_CHARSET 不得包含禁用字符 '" + bad + "'");
        }
        assertEquals(62, allSafe.size() + forbidden.size(),
                "SAFE_CHARSET 与明确列举的禁用字符应完整划分 62 个 ASCII 字母数字");

        // 4. 零容忍易混组一个都不能出现
        for (String group : ZERO_TOLERANCE_GROUPS) {
            for (char ch : group.toCharArray()) {
                assertFalse(allSafe.contains(ch),
                        "零容忍易混组 [" + group + "] 中的字符 '" + ch + "' 不得出现在安全字符集");
            }
        }

        // 5. 数字/字母易混组最多保留数字本身，对应的字母必须全部剔除
        for (Map.Entry<String, Character> entry : DIGIT_ONLY_CONFUSABLE_GROUPS.entrySet()) {
            String group = entry.getKey();
            char allowedDigit = entry.getValue();
            List<Character> present = new ArrayList<>();
            for (char ch : group.toCharArray()) {
                if (allSafe.contains(ch)) {
                    present.add(ch);
                }
            }
            assertTrue(present.size() <= 1,
                    "易混组 [" + group + "] 出现多个字符，存在误读风险: " + present);
            for (char ch : present) {
                assertEquals(allowedDigit, ch,
                        "易混组 [" + group + "] 仅允许保留数字 '" + allowedDigit + "'，实际保留了 '" + ch + "'");
            }
        }
    }

    @Test
    @DisplayName("generatePassword 大样本校验：长度边界（<3/3/6/10/20）、三类必含、零易混字符、无 rn、打乱有效")
    void generatePasswordLengthBoundariesAndCompositionOverLargeSample() {
        int[] requestedLengths = {-5, 0, 1, 2, 3, 6, 10, 20};
        int samplesPerLength = 1500;

        for (int reqLen : requestedLengths) {
            int expectedLen = Math.max(reqLen, 3);
            Set<Character> observedChars = new HashSet<>();
            Set<String> uniquePasswords = new HashSet<>();
            boolean firstPosHasLower = false;
            boolean firstPosHasUpper = false;
            boolean firstPosHasDigit = false;

            for (int i = 0; i < samplesPerLength; i++) {
                String pwd = AccountGenerator.generatePassword(reqLen);
                assertUnambiguousPassword(pwd, expectedLen);
                uniquePasswords.add(pwd);

                for (int k = 0; k < pwd.length(); k++) {
                    observedChars.add(pwd.charAt(k));
                }
                char first = pwd.charAt(0);
                if (AccountGenerator.SAFE_LOWERCASE.indexOf(first) >= 0) firstPosHasLower = true;
                if (AccountGenerator.SAFE_UPPERCASE.indexOf(first) >= 0) firstPosHasUpper = true;
                if (AccountGenerator.SAFE_DIGITS.indexOf(first) >= 0) firstPosHasDigit = true;
            }

            // 确认 Fisher-Yates 洗牌生效：第 0 位不会固定为小写字母
            assertTrue(firstPosHasLower && firstPosHasUpper && firstPosHasDigit,
                    "len=" + reqLen + " 时第 0 位应均匀覆盖小写/大写/数字，说明洗牌生效");

            if (expectedLen >= 10) {
                // 1500 * 10 = 15000 字符样本应完整覆盖 24 个安全字符，无死字符
                assertEquals(toCharSet(AccountGenerator.SAFE_CHARSET), observedChars,
                        "len=" + reqLen + " 大样本应覆盖全部 24 个安全字符");
                assertTrue(uniquePasswords.size() >= samplesPerLength - 5,
                        "len=" + reqLen + " 随机密码唯一性过低: " + uniquePasswords.size());
            }
        }
    }

    @Test
    @DisplayName("generateUsername 大样本校验：前缀、3 位补零序号、后缀长度（-1/0/3/6）与无易混字符")
    void generateUsernamePrefixZeroPaddedIndexAndUnambiguousSuffixOverLargeSample() {
        // 边界：suffixLen = 0 与负数时不应生成后缀，且 3 位补零及 >=1000 序号正确
        assertEquals("DHU001", AccountGenerator.generateUsername("DHU", 1, 0));
        assertEquals("DHU042", AccountGenerator.generateUsername("DHU", 42, 0));
        assertEquals("DHU999", AccountGenerator.generateUsername("DHU", 999, 0));
        assertEquals("DHU1000", AccountGenerator.generateUsername("DHU", 1000, 0));
        assertEquals("TEAM-007", AccountGenerator.generateUsername("TEAM-", 7, -1));

        int samples = 1500;
        for (int suffixLen : new int[]{3, 6}) {
            String prefix = "JINMA";
            Set<Character> observedSuffixChars = new HashSet<>();
            for (int i = 1; i <= samples; i++) {
                String username = AccountGenerator.generateUsername(prefix, i, suffixLen);
                String expectedHead = prefix + String.format("%03d", i);
                assertTrue(username.startsWith(expectedHead),
                        "用户名前缀与序号不符，expectedHead=" + expectedHead + ", actual=" + username);
                String suffix = username.substring(expectedHead.length());
                assertUnambiguousSuffix(suffix, suffixLen);
                for (int k = 0; k < suffix.length(); k++) {
                    observedSuffixChars.add(suffix.charAt(k));
                }
            }
            Set<Character> expectedSuffixAlphabet = toCharSet(
                    AccountGenerator.SAFE_LOWERCASE + AccountGenerator.SAFE_DIGITS);
            assertEquals(expectedSuffixAlphabet, observedSuffixChars,
                    "suffixLen=" + suffixLen + " 大样本应覆盖全部安全小写字母与安全数字");
        }
    }

    @Test
    @DisplayName("generateAccountsForBatch 批量入口：续接序号、3 位安全随机后缀、无歧义密码与必填时间戳")
    void generateAccountsForBatchUsesUnambiguousCharsetAndContinuesIndex() {
        AccountRepository accountRepo = mock(AccountRepository.class);
        RegistrationRepository regRepo = mock(RegistrationRepository.class);
        when(accountRepo.countByBatchId(11L)).thenReturn(5L);
        when(accountRepo.save(any(Account.class))).thenAnswer(inv -> inv.getArgument(0));

        AccountBatch batch = new AccountBatch();
        batch.setId(11L);
        batch.setFormId(3L);
        batch.setPrefix("ACM");
        batch.setPasswordLength(10);

        List<Registration> regs = new ArrayList<>();
        for (int i = 1; i <= 200; i++) {
            Registration reg = new Registration();
            reg.setId(1000L + i);
            reg.setFormId(3L);
            if (i == 200) {
                reg.setData(null); // 边界：空 data 不应 NPE
            } else {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("name", "选手" + i);
                reg.setData(data);
            }
            regs.add(reg);
        }

        AccountGenerator generator = new AccountGenerator(accountRepo, regRepo);
        List<Account> generated = generator.generateAccountsForBatch(batch, regs);

        assertEquals(200, generated.size());
        for (int i = 0; i < generated.size(); i++) {
            Account acc = generated.get(i);
            int expectedIndex = 6 + i; // existingCount(5) + 1..200
            String expectedHead = "ACM" + String.format("%03d", expectedIndex);

            assertEquals(11L, acc.getBatchId());
            assertEquals(1001L + i, acc.getRegistrationId());
            assertEquals("pending", acc.getStatus());
            assertNotNull(acc.getCreatedAt(), "created_at 不得为 null");
            assertNotNull(acc.getUpdatedAt(), "updated_at 不得为 null");
            assertEquals(i == 199 ? "" : "选手" + (i + 1), acc.getDisplayName());

            assertTrue(acc.getUsername().startsWith(expectedHead),
                    "批次用户名应续接序号 " + expectedHead + "，实际=" + acc.getUsername());
            String suffix = acc.getUsername().substring(expectedHead.length());
            assertUnambiguousSuffix(suffix, 3);
            assertUnambiguousPassword(acc.getPassword(), 10);
        }
    }

    @Test
    @DisplayName("getUnassignedRegistrations 增量过滤：跳过已有非废弃账号的报名记录并保持顺序")
    void getUnassignedRegistrationsSkipsAlreadyAssignedNonAbandonedRecords() {
        AccountRepository accountRepo = mock(AccountRepository.class);
        RegistrationRepository regRepo = mock(RegistrationRepository.class);

        Registration r1 = new Registration();
        r1.setId(1L);
        Registration r2 = new Registration();
        r2.setId(2L);
        Registration r3 = new Registration();
        r3.setId(3L);
        when(regRepo.findByFormIdOrderByIdAsc(7L)).thenReturn(List.of(r1, r2, r3));
        when(accountRepo.findNonAbandonedRegistrationIdsByBatchId(9L)).thenReturn(List.of(2L));

        AccountGenerator generator = new AccountGenerator(accountRepo, regRepo);
        List<Registration> unassigned = generator.getUnassignedRegistrations(7L, 9L);

        assertEquals(List.of(1L, 3L), unassigned.stream().map(Registration::getId).toList());
    }
}
