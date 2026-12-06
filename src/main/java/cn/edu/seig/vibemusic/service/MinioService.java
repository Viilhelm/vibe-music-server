package cn.edu.seig.vibemusic.service;

import org.springframework.web.multipart.MultipartFile;

import java.util.Collection;

public interface MinioService {
    /**
     * 上传文件到 MinIO
     * @param file   要上传的文件
     * @param folder 存储文件的目录
     * @return 文件访问 URL
     */
    String uploadFile(MultipartFile file, String folder);

    /**
     * 删除 MinIO 文件
     * @param fileUrl 文件 URL
     */
    void deleteFile(String fileUrl);

    /**
     * 数据库改完之后再删文件：在事务里调用时等提交后才删，回滚就不删；不在事务里则立即删。
     * 删除失败只记日志，不影响已经成功的数据库操作（宁可留下孤儿文件，也不留下指向空文件的记录）。
     *
     * @param fileUrls 文件 URL，null 和空串会被跳过
     */
    void deleteFilesAfterCommit(Collection<String> fileUrls);

}
