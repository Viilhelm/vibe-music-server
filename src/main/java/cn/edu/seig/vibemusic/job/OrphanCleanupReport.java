package cn.edu.seig.vibemusic.job;

import java.util.List;

/**
 * 一次孤儿文件清理的结果
 *
 * @param dryRun         只找不删
 * @param scanned        受管目录里一共扫到多少个文件
 * @param referenced     数据库里引用了多少个本存储桶的文件
 * @param unrecognized   数据库里认不出是本存储桶文件的地址数（例如指向别的存储桶），这些地址不会保护任何文件
 * @param skippedRecent  太新、还不能判断的文件数（可能刚上传、数据库还没写）
 * @param orphanCount    找到的孤儿文件数
 * @param orphans        孤儿文件名（最多列 {@link OrphanFileCleaner#MAX_LISTED} 个）
 * @param deleted        实际删掉的数量
 * @param failed         删除失败的数量
 * @param aborted        是否放弃了这次清理
 * @param abortReason    放弃的原因
 */
public record OrphanCleanupReport(
        boolean dryRun,
        int scanned,
        int referenced,
        int unrecognized,
        int skippedRecent,
        int orphanCount,
        List<String> orphans,
        int deleted,
        int failed,
        boolean aborted,
        String abortReason
) {

    static OrphanCleanupReport aborted(boolean dryRun, String reason) {
        return new OrphanCleanupReport(dryRun, 0, 0, 0, 0, 0, List.of(), 0, 0, true, reason);
    }
}
