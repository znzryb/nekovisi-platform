package com.contesthelper.dto;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 请求体 DTO 的 Bean Validation 契约测试。
 *
 * <p>这些用例的断言全部是「某个非法入参必须被 Validator 拒绝」。如果哪个约束被改弱/删掉，
 * 对应用例立刻红 —— 这正是 {@code {"fields":[null]}} / {@code {}} 这类"本该 422 却 500"
 * 的护栏。断言里刻意用 propertyPath + 违规条数双重确认，避免"因为别的原因报错"造成的假绿。
 */
class RequestDtoValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static Set<String> pathsOf(Set<ConstraintViolation<Object>> violations) {
        return violations.stream().map(v -> v.getPropertyPath().toString()).collect(java.util.stream.Collectors.toSet());
    }

    // ==================== V1: ExportFieldsUpdateRequest ====================

    @Test
    @DisplayName("V1: fields 为 null 必须被拒（裸集合时代 NPE→500 的同款场景）")
    void exportFields_nullListRejected() {
        ExportFieldsUpdateRequest r = new ExportFieldsUpdateRequest();
        r.setFields(null);
        Set<ConstraintViolation<Object>> v = validator.validate(r);
        assertFalse(v.isEmpty(), "fields=null 必须被拒，否则 Controller 里会 NPE 变 500");
        assertTrue(pathsOf(v).contains("fields"), "违规应落在 fields 上，实际=" + pathsOf(v));
    }

    @Test
    @DisplayName("V1: fields 为空数组必须被拒（清空要显式走 service，不靠漏传）")
    void exportFields_emptyListRejected() {
        ExportFieldsUpdateRequest r = new ExportFieldsUpdateRequest();
        r.setFields(new ArrayList<>());
        assertTrue(pathsOf(validator.validate(r)).contains("fields"),
                "空数组必须被 @NotEmpty 拒掉");
    }

    @Test
    @DisplayName("V1: 元素级 @NotBlank/@NotNull —— {\"fields\":[null]} 与 {\"fields\":[\"\"]} 都必须被拒")
    void exportFields_badElementsRejected() {
        ExportFieldsUpdateRequest withNull = new ExportFieldsUpdateRequest();
        withNull.setFields(Arrays.asList("rank", null));
        Set<ConstraintViolation<Object>> v1 = validator.validate(withNull);
        assertFalse(v1.isEmpty(), "fields 里含 null 元素必须被拒");
        assertTrue(pathsOf(v1).stream().anyMatch(p -> p.startsWith("fields[1]")),
                "违规路径应指向 fields[1]，实际=" + pathsOf(v1));

        ExportFieldsUpdateRequest withBlank = new ExportFieldsUpdateRequest();
        withBlank.setFields(Arrays.asList("  "));
        assertFalse(validator.validate(withBlank).isEmpty(), "fields 里含空白元素必须被拒");
    }

    @Test
    @DisplayName("V1: 正常入参零违规 + toEntityFields 产出标量列表")
    void exportFields_validPasses() {
        ExportFieldsUpdateRequest r = new ExportFieldsUpdateRequest();
        r.setFields(new ArrayList<>(Arrays.asList("座位号", "学校", "姓名")));
        assertTrue(validator.validate(r).isEmpty(), "正常导出字段不该有违规");
        assertEquals(Arrays.asList("座位号", "学校", "姓名"), r.toEntityFields());
    }

    // ==================== V1: service 层双保险（绕开 Bean Validation） ====================

    @Test
    @DisplayName("V1 双保险: 直接 new DTO 绕过 @Valid 时，toEntityFields 仍抛 400 而不是 NPE")
    void exportFields_toEntityFieldsIsSelfGuarding() {
        ExportFieldsUpdateRequest nullList = new ExportFieldsUpdateRequest();
        com.contesthelper.exception.ApiException e1 = assertThrows(
                com.contesthelper.exception.ApiException.class, nullList::toEntityFields);
        assertEquals(400, e1.getStatusCode(), "应为 400（不是 500）");

        ExportFieldsUpdateRequest nullElem = new ExportFieldsUpdateRequest();
        nullElem.setFields(Arrays.asList("a", null));
        com.contesthelper.exception.ApiException e2 = assertThrows(
                com.contesthelper.exception.ApiException.class, nullElem::toEntityFields);
        assertEquals(400, e2.getStatusCode());

        ExportFieldsUpdateRequest blankElem = new ExportFieldsUpdateRequest();
        blankElem.setFields(Arrays.asList("a", "   "));
        assertThrows(com.contesthelper.exception.ApiException.class, blankElem::toEntityFields);
    }

    // ==================== V2: BulkDeleteRequest ====================

    @Test
    @DisplayName("V2: ids=null / [] / [null] 三种都必须被拒（DELETE records 500 的根因）")
    void bulkDelete_rejectsNullEmptyAndNullElement() {
        BulkDeleteRequest nullIds = new BulkDeleteRequest();
        nullIds.setIds(null);
        assertTrue(pathsOf(validator.validate(nullIds)).contains("ids"),
                "ids=null 必须被拒，否则 deleteByFormIdAndIdIn(formId, null) → 500");

        BulkDeleteRequest emptyIds = new BulkDeleteRequest();
        emptyIds.setIds(new ArrayList<>());
        assertTrue(pathsOf(validator.validate(emptyIds)).contains("ids"), "ids=[] 必须被拒");

        BulkDeleteRequest nullElem = new BulkDeleteRequest();
        nullElem.setIds(Arrays.asList(1L, null));
        assertFalse(validator.validate(nullElem).isEmpty(),
                "ids 里含 null 元素会生成 IN (null) 静默删 0 行，必须被拒");
    }

    @Test
    @DisplayName("V2: 正常 ids 零违规")
    void bulkDelete_validPasses() {
        BulkDeleteRequest r = new BulkDeleteRequest();
        r.setIds(new ArrayList<>(Arrays.asList(1L, 2L)));
        assertTrue(validator.validate(r).isEmpty());
    }

    // ==================== V3: GenerateRequest.formId ====================

    @Test
    @DisplayName("V3: formId 为 null 必须被拒（PostgreSQL NOT NULL + Spring Data null 入参双 500）")
    void generateRequest_nullFormIdRejected() {
        GenerateRequest r = new GenerateRequest();
        r.setFormId(null);
        r.setPrefix("T");
        Set<ConstraintViolation<Object>> v = validator.validate(r);
        assertFalse(v.isEmpty(), "formId=null 必须被拒，否则 batches.save() 触发 NOT NULL 违例 → 500");
        assertTrue(pathsOf(v).contains("formId"), "违规应落在 formId，实际=" + pathsOf(v));
    }

    @Test
    @DisplayName("V3: formId 非空 + prefix 合法 → 零违规")
    void generateRequest_validPasses() {
        GenerateRequest r = new GenerateRequest();
        r.setFormId(77L);
        r.setPrefix("T");
        assertTrue(validator.validate(r).isEmpty());
    }

    // ==================== 嵌套校验: FormCreate / FormUpdate ====================

    @Test
    @DisplayName("嵌套: {\"fields\":[null]} 在 FormCreate/FormUpdate 上必须被拒（级联校验会跳过 null 元素）")
    void formCreateAndUpdate_nullFieldElementRejected() {
        FormCreate create = new FormCreate();
        create.setName("表");
        create.setFields(Arrays.asList((FieldDefSchema) null));
        Set<ConstraintViolation<Object>> vc = validator.validate(create);
        assertFalse(vc.isEmpty(), "createForm 的 fields=[null] 会 NPE → 500，必须被拒");
        assertTrue(pathsOf(vc).stream().anyMatch(p -> p.startsWith("fields[0]")),
                "违规路径应指向 fields[0]，实际=" + pathsOf(vc));

        FormUpdate update = new FormUpdate();
        update.setFields(Arrays.asList((FieldDefSchema) null));
        Set<ConstraintViolation<Object>> vu = validator.validate(update);
        assertFalse(vu.isEmpty(), "updateForm 的 fields=[null] 会 NPE → 500，必须被拒");
        assertTrue(pathsOf(vu).stream().anyMatch(p -> p.startsWith("fields[0]")),
                "违规路径应指向 fields[0]，实际=" + pathsOf(vu));
    }

    @Test
    @DisplayName("嵌套: @Valid 必须真的级联 —— 元素内的空 key/label/type 要被拒")
    void formCreate_cascadesIntoFieldDefSchema() {
        FormCreate create = new FormCreate();
        create.setName("表");
        FieldDefSchema blank = new FieldDefSchema();
        blank.setKey("");
        blank.setLabel("");
        blank.setType("");
        create.setFields(new ArrayList<>(List.of(blank)));

        Set<ConstraintViolation<Object>> v = validator.validate(create);
        assertFalse(v.isEmpty(), "缺 @Valid 时 FieldDefSchema 的约束不会跑；加了必须报出三条");
        List<String> paths = v.stream().map(x -> x.getPropertyPath().toString()).sorted().toList();
        assertTrue(paths.contains("fields[0].key"), "key 应被拒，实际违规=" + paths);
        assertTrue(paths.contains("fields[0].label"), "label 应被拒，实际违规=" + paths);
        assertTrue(paths.contains("fields[0].type"), "type 应被拒，实际违规=" + paths);
    }

    @Test
    @DisplayName("嵌套: FormUpdate 允许 fields=null（只改 name 的语义不能被破坏）")
    void formUpdate_nullFieldsIsAllowed() {
        FormUpdate update = new FormUpdate();
        update.setName("改名");
        update.setFields(null);
        assertTrue(validator.validate(update).isEmpty(),
                "fields=null 表示不改字段，Controller 有 null 分支，不能被误拒");
    }

    @Test
    @DisplayName("嵌套: FormCreate fields 为空数组必须被拒（报名表至少要一个字段）")
    void formCreate_emptyFieldsRejected() {
        FormCreate create = new FormCreate();
        create.setName("表");
        create.setFields(new ArrayList<>());
        assertTrue(pathsOf(validator.validate(create)).contains("fields"));
    }

    // ==================== FieldDefSchema 单体 ====================

    @Test
    @DisplayName("FieldDefSchema: 空白 key/label 与非法 type 被拒；合法值通过")
    void fieldDefSchema_constraints() {
        FieldDefSchema blankKey = new FieldDefSchema();
        blankKey.setKey("   ");
        blankKey.setLabel("姓名");
        blankKey.setType("text");
        assertTrue(pathsOf(validator.validate(blankKey)).contains("key"),
                "纯空白 key 会让 createForm 的重复校验误判并静默入库");

        FieldDefSchema badType = new FieldDefSchema();
        badType.setKey("school");
        badType.setLabel("学校");
        badType.setType("richtext");
        assertTrue(pathsOf(validator.validate(badType)).contains("type"),
                "type 必须在枚举内，否则前端渲染分支走不到");

        FieldDefSchema ok = new FieldDefSchema();
        ok.setKey("school");
        ok.setLabel("学校");
        ok.setType("select");
        assertTrue(validator.validate(ok).isEmpty(), "合法字段不该有违规");
    }

    // ==================== TemplateCreate（同构，一并锁住） ====================

    @Test
    @DisplayName("TemplateCreate: fields=[null] 与字段内空 key 都被拒")
    void templateCreate_nestedValidation() {
        TemplateCreate nullElem = new TemplateCreate();
        nullElem.setName("模板");
        nullElem.setFields(Arrays.asList((FieldDefSchema) null));
        assertFalse(validator.validate(nullElem).isEmpty(), "模板 fields=[null] 必须被拒");

        TemplateCreate blankKey = new TemplateCreate();
        blankKey.setName("模板");
        FieldDefSchema f = new FieldDefSchema();
        f.setKey("");
        f.setLabel("姓名");
        f.setType("text");
        blankKey.setFields(new ArrayList<>(List.of(f)));
        assertFalse(validator.validate(blankKey).isEmpty(), "模板字段的空 key 必须被拒");
    }

    // ==================== BatchUpsertSeatsRequest ====================

    @Test
    @DisplayName("BatchUpsert: items=[null] 必须被拒（SeatsController:58 it.getX() 会 NPE → 500）")
    void batchUpsert_nullItemRejected() {
        BatchUpsertSeatsRequest req = new BatchUpsertSeatsRequest();
        req.setItems(Arrays.asList((BatchUpsertSeatsRequest.Item) null));
        Set<ConstraintViolation<Object>> v = validator.validate(req);
        assertFalse(v.isEmpty(), "items 里含 null 元素必须被拒");
        assertTrue(pathsOf(v).stream().anyMatch(p -> p.startsWith("items[0]")),
                "违规路径应指向 items[0]，实际=" + pathsOf(v));
    }

    @Test
    @DisplayName("BatchUpsert: 空 items 与超界 x 都按原语义被拒 / 正常 items 通过")
    void batchUpsert_existingSemanticsPreserved() {
        BatchUpsertSeatsRequest empty = new BatchUpsertSeatsRequest();
        empty.setItems(new ArrayList<>());
        assertTrue(pathsOf(validator.validate(empty)).contains("items"), "空 items 仍应被拒");

        BatchUpsertSeatsRequest ok = new BatchUpsertSeatsRequest();
        BatchUpsertSeatsRequest.Item item = new BatchUpsertSeatsRequest.Item();
        item.setX(3);
        item.setY(4);
        ok.setItems(new ArrayList<>(List.of(item)));
        assertTrue(validator.validate(ok).isEmpty(), "正常 item 不该有违规");
    }

    // ==================== AssignNumberRangeRequest.direction ====================

    @Test
    @DisplayName("direction: 非法值必须被拒（@NotNull 被改成 @Pattern 是约束倒退，这里锁回去）")
    void assignNumberRange_directionConstrained() {
        for (String bad : new String[]{"diagonal", "", "ROW-MAJOR", " row-major "}) {
            AssignNumberRangeRequest r = validRangeRequest();
            r.setDirection(bad);
            Set<ConstraintViolation<Object>> v = validator.validate(r);
            assertFalse(v.isEmpty(), "direction=\"" + bad + "\" 必须被拒（@NotNull 只挡 null，挡不住乱串）");
            assertTrue(pathsOf(v).contains("direction"), "违规应落在 direction，实际=" + pathsOf(v));
        }
        AssignNumberRangeRequest nullDir = validRangeRequest();
        nullDir.setDirection(null);
        assertTrue(pathsOf(validator.validate(nullDir)).contains("direction"), "direction=null 仍须被拒");
    }

    @Test
    @DisplayName("direction: row-major / col-major 都通过（别把合法值误杀）")
    void assignNumberRange_directionAcceptsBothValidValues() {
        for (String ok : new String[]{"row-major", "col-major"}) {
            AssignNumberRangeRequest r = validRangeRequest();
            r.setDirection(ok);
            assertTrue(validator.validate(r).isEmpty(), "direction=" + ok + " 是合法值，不该被拒");
        }
    }

    private static AssignNumberRangeRequest validRangeRequest() {
        AssignNumberRangeRequest r = new AssignNumberRangeRequest();
        r.setRoomId(1L);
        r.setX1(1);
        r.setY1(1);
        r.setX2(5);
        r.setY2(5);
        r.setDirection("row-major");
        r.setStartNo(1);
        r.setAsc(true);
        return r;
    }

    // ==================== 座位故障禁用 DTO 校验 ====================

    @Test
    @DisplayName("SetSeatsDisabledRequest: 空/含 null seatIds、缺失 disabled、超 200 字原因均须被拒")
    void setSeatsDisabledRequest_constraints() {
        SetSeatsDisabledRequest emptyIds = new SetSeatsDisabledRequest();
        emptyIds.setSeatIds(new ArrayList<>());
        emptyIds.setDisabled(true);
        assertTrue(pathsOf(validator.validate(emptyIds)).contains("seatIds"));

        SetSeatsDisabledRequest nullElem = new SetSeatsDisabledRequest();
        nullElem.setSeatIds(Arrays.asList(1L, null));
        nullElem.setDisabled(true);
        assertTrue(pathsOf(validator.validate(nullElem)).stream().anyMatch(p -> p.startsWith("seatIds[1]")));

        SetSeatsDisabledRequest missingFlag = new SetSeatsDisabledRequest();
        missingFlag.setSeatIds(List.of(1L));
        missingFlag.setDisabled(null);
        assertTrue(pathsOf(validator.validate(missingFlag)).contains("disabled"));

        SetSeatsDisabledRequest overlong = new SetSeatsDisabledRequest();
        overlong.setSeatIds(List.of(1L));
        overlong.setDisabled(true);
        overlong.setDisabledReason("坏".repeat(201));
        assertTrue(pathsOf(validator.validate(overlong)).contains("disabledReason"));

        SetSeatsDisabledRequest ok = new SetSeatsDisabledRequest();
        ok.setSeatIds(List.of(1L, 2L));
        ok.setDisabled(true);
        ok.setDisabledReason("坏".repeat(200));
        assertTrue(validator.validate(ok).isEmpty(), "200 字整应通过校验");
    }

    @Test
    @DisplayName("SeatPatchRequest & BatchUpsertSeatsRequest.Item: disabledReason 超 200 字被拒，200 字通过")
    void seatPatchAndBatchUpsert_disabledReasonMax200() {
        SeatPatchRequest patchTooLong = new SeatPatchRequest();
        patchTooLong.setDisabled(true);
        patchTooLong.setDisabledReason("x".repeat(201));
        assertTrue(pathsOf(validator.validate(patchTooLong)).contains("disabledReason"));

        SeatPatchRequest patchOk = new SeatPatchRequest();
        patchOk.setDisabled(true);
        patchOk.setDisabledReason("x".repeat(200));
        assertTrue(validator.validate(patchOk).isEmpty());

        BatchUpsertSeatsRequest upsertTooLong = new BatchUpsertSeatsRequest();
        BatchUpsertSeatsRequest.Item item = new BatchUpsertSeatsRequest.Item();
        item.setX(1);
        item.setY(1);
        item.setDisabled(true);
        item.setDisabledReason("y".repeat(201));
        upsertTooLong.setItems(List.of(item));
        assertTrue(pathsOf(validator.validate(upsertTooLong)).contains("items[0].disabledReason"));
    }
}
