package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestAccount;
import com.contesthelper.model.Registration;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.repository.ContestAccountRepository;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.repository.RegistrationRepository;
import com.contesthelper.repository.SeatAssignmentRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ContestAccountService.generateContestAccounts 结构性错误抛 ApiException 测试。
 *
 * 业务可恢复错误（部分账号生成失败等）走 errors list，不抛异常。
 * 结构性错误（比赛/报名表不存在）必须抛 ApiException 4xx，让 HTTP 层映射为 404。
 */
class ContestAccountServiceTest {

    private final ContestRepository contests = mock(ContestRepository.class);
    private final RegistrationFormRepository forms = mock(RegistrationFormRepository.class);
    private final RegistrationRepository registrations = mock(RegistrationRepository.class);
    private final SeatAssignmentRepository seatAssignments = mock(SeatAssignmentRepository.class);
    private final ContestAccountRepository contestAccounts = mock(ContestAccountRepository.class);

    private ContestAccountService newService() {
        return new ContestAccountService(
            contests, forms, registrations, seatAssignments, contestAccounts, mock(PushTaskService.class));
    }

    @Test
    void generateContestAccountsContestNotFoundThrows404() {
        when(contests.findLockedById(99L)).thenReturn(Optional.empty());
        ContestAccountService svc = newService();
        ApiException ex = assertThrows(ApiException.class,
            () -> svc.generateContestAccounts(99L));
        assertEquals(404, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("比赛不存在"));
    }

    @Test
    void generateContestAccountsFormNotFoundThrows404() {
        Contest c = new Contest();
        c.setId(1L);
        c.setFormId(7L);
        when(contests.findLockedById(1L)).thenReturn(Optional.of(c));
        when(forms.findById(7L)).thenReturn(Optional.empty());

        ContestAccountService svc = newService();
        ApiException ex = assertThrows(ApiException.class,
            () -> svc.generateContestAccounts(1L));
        assertEquals(404, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("报名表"));
    }

    @Test
    @DisplayName("比赛级正赛账号与批次入口共用严格无歧义密码契约，热身赛密码仍等于用户名")
    @SuppressWarnings("unchecked")
    void generateContestAccountsUsesUnambiguousCharsetAndPreservesWarmupContract() {
        Contest contest = new Contest();
        contest.setId(10L);
        contest.setFormId(20L);
        contest.setPrefix("JINMA");
        contest.setStatus("draft");
        contest.setPasswordLength(null); // 未设置时应默认 10 位，覆盖参数为 12 位时以覆盖值为准
        contest.setWarmupStartTime("2026-12-01T09:00:00+08:00");

        RegistrationForm form = new RegistrationForm();
        form.setId(20L);
        form.setFields(List.of(
                Map.of("key", "school", "label", "学校"),
                Map.of("key", "name", "label", "姓名")));

        List<Registration> regs = new ArrayList<>();
        for (int i = 1; i <= 200; i++) {
            Registration reg = new Registration();
            reg.setId((long) i);
            reg.setFormId(20L);
            reg.setData(Map.of("school", "DHU", "name", "选手" + i));
            regs.add(reg);
        }

        when(contests.findLockedById(10L)).thenReturn(Optional.of(contest));
        when(forms.findById(20L)).thenReturn(Optional.of(form));
        when(seatAssignments.findByContestIdAndRegistrationIdIsNotNull(10L)).thenReturn(List.of());
        when(contestAccounts.findByContestIdAndAccountType(10L, "contest")).thenReturn(List.of());
        when(contestAccounts.findByContestIdAndAccountType(10L, "warmup")).thenReturn(List.of());
        when(contestAccounts.findRegistrationIdsByContestIdAndAccountType(10L, "contest")).thenReturn(List.of());
        when(contestAccounts.findRegistrationIdsByContestIdAndAccountType(10L, "warmup")).thenReturn(List.of());
        when(registrations.findByFormIdOrderByIdAsc(20L)).thenReturn(regs);

        ContestAccountService svc = newService();
        Map<String, Object> resp = svc.generateContestAccounts(10L, 12);

        assertEquals(400, resp.get("generated_count"));
        assertEquals(List.of(), resp.get("errors"));
        assertEquals(12, contest.getPasswordLength());

        ArgumentCaptor<List<ContestAccount>> captor = ArgumentCaptor.forClass(List.class);
        verify(contestAccounts, times(2)).saveAll(captor.capture());

        List<ContestAccount> contestSaved = captor.getAllValues().get(0);
        List<ContestAccount> warmupSaved = captor.getAllValues().get(1);
        assertEquals(200, contestSaved.size());
        assertEquals(200, warmupSaved.size());

        for (int i = 0; i < 200; i++) {
            ContestAccount ca = contestSaved.get(i);
            assertEquals("contest", ca.getAccountType());
            assertEquals(String.format("JINMA%03d", i + 1), ca.getUsername());
            assertEquals("DHU-选手" + (i + 1), ca.getDisplayName());
            AccountGeneratorTest.assertUnambiguousPassword(ca.getPassword(), 12);

            ContestAccount wa = warmupSaved.get(i);
            assertEquals("warmup", wa.getAccountType());
            assertEquals(String.format("JINMA-%03d", i + 1), wa.getUsername());
            assertEquals(wa.getUsername(), wa.getPassword(), "热身赛账号密码契约必须保持等于用户名");
        }
    }

    @Test
    @DisplayName("增量生成与幂等性：保留既有正赛老账号不覆盖，续接序号生成无歧义新密码，重复调用零新增")
    @SuppressWarnings("unchecked")
    void generateContestAccountsIncrementalAndIdempotentPreservesExistingLegacyAccounts() {
        Contest contest = new Contest();
        contest.setId(30L);
        contest.setFormId(40L);
        contest.setPrefix("DHU");
        contest.setStatus("draft");
        contest.setPasswordLength(null); // 默认 10 位
        contest.setWarmupStartTime("2026-12-01T09:00:00+08:00");

        RegistrationForm form = new RegistrationForm();
        form.setId(40L);
        form.setFields(List.of(Map.of("key", "name", "label", "姓名")));

        Registration r1 = new Registration();
        r1.setId(101L);
        r1.setFormId(40L);
        r1.setData(Map.of("name", "老选手"));

        Registration r2 = new Registration();
        r2.setId(102L);
        r2.setFormId(40L);
        r2.setData(Map.of("name", "新选手"));

        // 历史已存在正赛账号（含旧字符集密码 O0l1I），但尚未生成热身赛账号
        ContestAccount existingLegacyContest = ContestAccount.builder()
                .id(501L)
                .contestId(30L)
                .registrationId(101L)
                .accountType("contest")
                .username("DHU001")
                .password("O0l1I2Z5S8")
                .displayName("老选手")
                .pushStatus("pushed")
                .build();

        when(contests.findLockedById(30L)).thenReturn(Optional.of(contest));
        when(forms.findById(40L)).thenReturn(Optional.of(form));
        when(seatAssignments.findByContestIdAndRegistrationIdIsNotNull(30L)).thenReturn(List.of());
        when(registrations.findByFormIdOrderByIdAsc(40L)).thenReturn(List.of(r1, r2));

        // 第一次调用：r1 已有正赛账号无热身赛，r2 两者皆无
        when(contestAccounts.findByContestIdAndAccountType(30L, "contest")).thenReturn(List.of(existingLegacyContest));
        when(contestAccounts.findByContestIdAndAccountType(30L, "warmup")).thenReturn(List.of());
        when(contestAccounts.findRegistrationIdsByContestIdAndAccountType(30L, "contest")).thenReturn(List.of(101L));
        when(contestAccounts.findRegistrationIdsByContestIdAndAccountType(30L, "warmup")).thenReturn(List.of());

        ContestAccountService svc = newService();
        Map<String, Object> firstResp = svc.generateContestAccounts(30L);

        assertEquals(3, firstResp.get("generated_count")); // r2 正赛(1) + r1/r2 热身赛(2)
        assertEquals("O0l1I2Z5S8", existingLegacyContest.getPassword(), "既有老账号密码不得被篡改");

        ArgumentCaptor<List<ContestAccount>> captor = ArgumentCaptor.forClass(List.class);
        verify(contestAccounts, times(2)).saveAll(captor.capture());

        List<ContestAccount> newContest = captor.getAllValues().get(0);
        assertEquals(1, newContest.size());
        assertEquals(102L, newContest.get(0).getRegistrationId());
        assertEquals("DHU002", newContest.get(0).getUsername());
        AccountGeneratorTest.assertUnambiguousPassword(newContest.get(0).getPassword(), 10);

        List<ContestAccount> newWarmup = captor.getAllValues().get(1);
        assertEquals(2, newWarmup.size());
        assertEquals(List.of("DHU-001", "DHU-002"), newWarmup.stream().map(ContestAccount::getUsername).toList());
        for (ContestAccount wa : newWarmup) {
            assertEquals(wa.getUsername(), wa.getPassword());
        }

        // 第二次调用（幂等性）：两套账号均已补齐 → 应零新增、不再调用 saveAll
        when(contestAccounts.findRegistrationIdsByContestIdAndAccountType(30L, "contest"))
                .thenReturn(List.of(101L, 102L));
        when(contestAccounts.findRegistrationIdsByContestIdAndAccountType(30L, "warmup"))
                .thenReturn(List.of(101L, 102L));

        Map<String, Object> secondResp = svc.generateContestAccounts(30L);
        assertEquals(0, secondResp.get("generated_count"));
        verify(contestAccounts, times(2)).saveAll(any()); // 仍只有第一次那 2 次，无新增写入
    }

    @Test
    @DisplayName("密码长度越界（<6 或 >20）前置抛 400 且绝不写库")
    void generateContestAccountsRejectsOutOfRangePasswordLength() {
        Contest contest = new Contest();
        contest.setId(50L);
        contest.setFormId(60L);
        contest.setStatus("draft");
        when(contests.findLockedById(50L)).thenReturn(Optional.of(contest));

        ContestAccountService svc = newService();
        ApiException tooShort = assertThrows(ApiException.class, () -> svc.generateContestAccounts(50L, 5));
        assertEquals(400, tooShort.getStatusCode());

        ApiException tooLong = assertThrows(ApiException.class, () -> svc.generateContestAccounts(50L, 21));
        assertEquals(400, tooLong.getStatusCode());

        verify(contestAccounts, never()).saveAll(any());
    }
}
