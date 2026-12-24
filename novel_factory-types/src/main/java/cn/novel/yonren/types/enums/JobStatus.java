package cn.novel.yonren.types.enums;


public enum JobStatus {

    /** 已创建，等待执行（排队中） */
    CREATED,

    /** 执行中 */
    RUNNING,

    /** 取消已受理，当前章完成后停止 */
    CANCELLING,

    /** 执行失败 */
    FAILED,

    /** 执行完成 */
    COMPLETED,

    /** 已取消 */
    CANCELLED,

    /** 章节已保留，等待重新分配预算。 */
    BUDGET_EXCEEDED,

    /** 计划与已确认的事实冲突，必须先调整。 */
    PLAN_ADJUSTMENT_REQUIRED,

    /** 已提交末章，终审缺答，禁止自动续写。 */
    PENDING_FINALE_AUDIT;

    public boolean terminal() {
        return switch (this) {
            case CREATED, RUNNING, CANCELLING -> false;
            default -> true;
        };
    }
}
