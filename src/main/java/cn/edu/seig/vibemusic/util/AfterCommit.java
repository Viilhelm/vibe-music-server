package cn.edu.seig.vibemusic.util;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 把“数据库之外”的副作用（删缓存、删 MinIO 文件）推迟到事务提交之后。
 * <p>
 * 在事务里调用时，动作登记到当前事务上，提交后才执行，回滚则直接丢弃；
 * 不在事务里时（单条 SQL 自动提交），调用时数据库已经写完，立即执行。
 */
public final class AfterCommit {

    private AfterCommit() {
    }

    public static void run(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
