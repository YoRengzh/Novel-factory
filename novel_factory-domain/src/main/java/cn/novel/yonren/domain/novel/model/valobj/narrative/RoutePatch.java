package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 受控路线与计划修订差异：显式记录影响范围、依据原因、保护项与具体操作，
 * 严禁修改已提交章与作者锁定约束。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RoutePatch(
        String patchId,
        Integer effectiveFrom,
        Scope scope,
        List<String> causes,
        List<String> protectedRefs,
        List<String> invalidatedSceneIds,
        List<Operation> operations,
        Status status,
        String rejectionReason) {

    public enum Scope {
        NONE,
        L0,
        L1,
        L2,
        L3,
        L4
    }

    public enum OperationKind {
        ADD_FORBIDDEN_ACTION,
        REPLACE_SCENE,
        REPLACE_BEAT,
        CANCEL_PROPOSAL,
        DEFER_EVENT,
        CHANGE_ROUTE,
        ACTIVATE_OBJECTIVE
    }

    public enum Status {
        PROPOSED,
        APPLIED,
        REJECTED,
        BLOCKED
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Operation(
            OperationKind op,
            String targetId,
            String detail,
            String reason) {
    }

    public RoutePatch {
        if (causes != null) {
            causes = Collections.unmodifiableList(new ArrayList<>(causes));
        }
        if (protectedRefs != null) {
            protectedRefs = Collections.unmodifiableList(new ArrayList<>(protectedRefs));
        }
        if (invalidatedSceneIds != null) {
            invalidatedSceneIds = Collections.unmodifiableList(new ArrayList<>(invalidatedSceneIds));
        }
        if (operations != null) {
            operations = Collections.unmodifiableList(new ArrayList<>(operations));
        }
    }
}
