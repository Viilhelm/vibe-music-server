-- 评论点赞记录表：已有数据库执行一次即可（新建库直接导入 vibe_music.sql，已包含这张表）。
-- (user_id, comment_id) 唯一索引保证一个用户对一条评论只能点赞一次。
-- tb_comment.like_count 原有的数值保持不变，之后的点赞 / 取消点赞在它的基础上加减。
CREATE TABLE IF NOT EXISTS `tb_comment_like`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '点赞记录 id',
  `user_id` bigint NOT NULL COMMENT '用户 id',
  `comment_id` bigint NOT NULL COMMENT '评论 id',
  `create_time` datetime NOT NULL COMMENT '点赞时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_comment_like_user_comment`(`user_id`, `comment_id`) USING BTREE,
  INDEX `fk_comment_like_comment_id`(`comment_id`) USING BTREE,
  CONSTRAINT `fk_comment_like_comment_id` FOREIGN KEY (`comment_id`) REFERENCES `tb_comment` (`id`) ON DELETE CASCADE ON UPDATE CASCADE,
  CONSTRAINT `fk_comment_like_user_id` FOREIGN KEY (`user_id`) REFERENCES `tb_user` (`id`) ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB COMMENT = '评论点赞记录';
