package world.willfrog.datafrog.server.httpapi;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 数据对象可见性：可读与属主可写分开判定。
 *
 * 可读：属主本人，或 visibility=public，或 source_type=system。
 * PENDING_PUBLIC 只通过属主分支可读。OWNER_VISIBLE 只对属主可读。
 * 系统对象（source_type=system）与 PUBLIC 一并计入可读；frog 决策出处 1df57f50
 * 仍待拍板这是否长期规则。列表 SQL 已包含 source_type=system。
 *
 * 属主可写（删除、申请公开）：owner 与当前 userId 完全相等。
 * 系统对象与他人公开对象对普通用户只读。
 */
@Component
public class VisibilityGuard {

    /** 属主可写：owner 与当前 userId 完全相等。owner 为空的脏数据一律不可写。 */
    public boolean isVisible(String owner, String userId) {
        return owner != null && owner.equals(userId);
    }

    /**
     * 可读：属主相等，或可见性为 public，或来源为 system。
     * visibility / sourceType 使用库侧小写字面（public、pending_public、system）。
     */
    public boolean isReadable(String owner, String userId, String visibility, String sourceType) {
        if (isVisible(owner, userId)) {
            return true;
        }
        if ("public".equals(visibility)) {
            return true;
        }
        return "system".equals(sourceType);
    }

    /** 删除、申请公开前的属主可写判定：不可写即 403，对应方案映射表的 FORBIDDEN_VISIBILITY。 */
    public void requireVisible(String owner, String userId) {
        if (!isVisible(owner, userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN_VISIBILITY", "数据对象对当前用户不可见");
        }
    }

    /** 详情、导出、下载、新鲜度、可用性详单前的可读判定：不可读即 403。 */
    public void requireReadable(String owner, String userId, String visibility, String sourceType) {
        if (!isReadable(owner, userId, visibility, sourceType)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN_VISIBILITY", "数据对象对当前用户不可见");
        }
    }
}
