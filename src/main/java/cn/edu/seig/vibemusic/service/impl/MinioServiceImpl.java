package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.constant.MessageConstant;
import cn.edu.seig.vibemusic.service.MinioService;
import cn.edu.seig.vibemusic.util.AfterCommit;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
public class MinioServiceImpl implements MinioService {

    private final MinioClient minioClient;

    @Value("${minio.bucket}")
    private String bucketName;

    @Value("${minio.endpoint}")
    private String endpoint;

    public MinioServiceImpl(MinioClient minioClient) {
        this.minioClient = minioClient;
    }

    /**
     * 上传文件到 Minio
     *
     * @param file   文件
     * @param folder 文件夹
     * @return 可访问的 URL
     */
    @Override
    public String uploadFile(MultipartFile file, String folder) {
        try {
            // 生成唯一文件名
            String fileName = folder + "/" + UUID.randomUUID() + "-" + file.getOriginalFilename();

            // 获取文件流
            InputStream inputStream = file.getInputStream();

            // 上传文件
            minioClient.putObject(
                    PutObjectArgs.builder()
                            .bucket(bucketName)
                            .object(fileName)
                            .stream(inputStream, file.getSize(), -1)
                            .contentType(file.getContentType())
                            .build()
            );

            // 返回可访问的 URL
            return endpoint + "/" + bucketName + "/" + fileName;

        } catch (Exception e) {
            throw new RuntimeException(MessageConstant.FILE_UPLOAD + MessageConstant.FAILED + "：" + e.getMessage());
        }
    }

    /**
     * 删除文件
     *
     * @param fileUrl 文件 URL
     */
    @Override
    public void deleteFile(String fileUrl) {
        String objectName = objectNameOf(fileUrl);
        if (objectName == null) {
            log.warn("不是本存储桶的文件，跳过删除：{}", fileUrl);
            return;
        }
        try {
            minioClient.removeObject(
                    RemoveObjectArgs.builder()
                            .bucket(bucketName)
                            .object(objectName)
                            .build()
            );

        } catch (Exception e) {
            throw new RuntimeException("文件删除失败: " + e.getMessage());
        }
    }

    /**
     * 不依赖 URL 里主机的写法：库里存的是上传当时的地址（初始数据是 http://localhost:9000/...），
     * 而 endpoint 配置可能换成 IP 或域名。以前用 endpoint 前缀去替换，对不上时把整个 URL 当成对象名去删，
     * MinIO 删除不存在的对象不会报错，结果文件一个都没删掉，也没有任何提示。
     */
    @Override
    public String objectNameOf(String fileUrl) {
        if (!StringUtils.hasText(fileUrl)) {
            return null;
        }
        // 与当前配置完全一致（endpoint 可以带路径前缀，例如放在反向代理后面）
        String configuredPrefix = endpoint + "/" + bucketName + "/";
        if (fileUrl.startsWith(configuredPrefix)) {
            return emptyToNull(fileUrl.substring(configuredPrefix.length()));
        }
        // 否则忽略主机，在路径里找 /{bucket}/，后面的部分就是对象名
        int schemeEnd = fileUrl.indexOf("://");
        int pathStart = fileUrl.indexOf('/', schemeEnd < 0 ? 0 : schemeEnd + 3);
        if (pathStart < 0) {
            return null;
        }
        String path = fileUrl.substring(pathStart);
        String bucketSegment = "/" + bucketName + "/";
        int at = path.indexOf(bucketSegment);
        return at < 0 ? null : emptyToNull(path.substring(at + bucketSegment.length()));
    }

    private static String emptyToNull(String value) {
        return value.isEmpty() ? null : value;
    }

    @Override
    public void deleteFilesAfterCommit(Collection<String> fileUrls) {
        List<String> urls = fileUrls.stream().filter(StringUtils::hasText).distinct().toList();
        if (!urls.isEmpty()) {
            AfterCommit.run(() -> urls.forEach(this::deleteQuietly));
        }
    }

    private void deleteQuietly(String fileUrl) {
        try {
            deleteFile(fileUrl);
        } catch (RuntimeException e) {
            log.warn("MinIO 文件删除失败，留下孤儿文件 {}: {}", fileUrl, e.getMessage());
        }
    }
}
