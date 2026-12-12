package cn.edu.seig.vibemusic.service.impl;

import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 从文件地址算出对象名。库里存的是上传当时的地址，主机写法可能和现在的 endpoint 配置不一样，
 * 以前用 endpoint 前缀去替换，对不上时什么都删不掉，也不报错。
 */
class MinioServiceImplTest {

    private final MinioClient minioClient = mock(MinioClient.class);
    private final MinioServiceImpl minioService = minioService("http://127.0.0.1:9000");

    private MinioServiceImpl minioService(String endpoint) {
        MinioServiceImpl service = new MinioServiceImpl(minioClient);
        ReflectionTestUtils.setField(service, "bucketName", "vibe-music-data");
        ReflectionTestUtils.setField(service, "endpoint", endpoint);
        return service;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            // 与配置一致
            "http://127.0.0.1:9000/vibe-music-data/songs/a.mp3                 | songs/a.mp3",
            // 初始数据和以前上传的文件用的是 localhost
            "http://localhost:9000/vibe-music-data/songs/a.mp3                 | songs/a.mp3",
            // 换了域名、协议或端口
            "https://music.example.com/vibe-music-data/users/u.jpg             | users/u.jpg",
            // 放在反向代理的子路径下
            "https://music.example.com/minio/vibe-music-data/users/u.jpg       | users/u.jpg",
            // 文件名带空格、撇号、中文，原样保留
            "http://localhost:9000/vibe-music-data/songs/x-Aaron Carter - Fool's Gold.mp3 | songs/x-Aaron Carter - Fool's Gold.mp3",
            "http://localhost:9000/vibe-music-data/songCovers/周杰伦 - 晴天.jpg  | songCovers/周杰伦 - 晴天.jpg",
            // 对象名里恰好也有存储桶名
            "http://localhost:9000/vibe-music-data/songs/vibe-music-data/a.mp3 | songs/vibe-music-data/a.mp3",
    })
    void objectNameOf_ignoresHowTheHostIsWritten(String url, String expected) {
        assertThat(minioService.objectNameOf(url)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "http://localhost:9000/other-bucket/songs/a.mp3",   // 别的存储桶
            "http://localhost:9000/vibe-music-data-old/a.mp3",  // 名字相近的存储桶
            "http://localhost:9000/vibe-music-data/",           // 只有存储桶，没有对象名
            "http://localhost:9000",
            "songs/a.mp3",
    })
    void objectNameOf_returnsNullForAnythingThatIsNotAFileInThisBucket(String url) {
        assertThat(minioService.objectNameOf(url)).isNull();
    }

    @Test
    void objectNameOf_worksWhenTheEndpointItselfHasAPath() {
        MinioServiceImpl behindProxy = minioService("https://music.example.com/minio");
        assertThat(behindProxy.objectNameOf("https://music.example.com/minio/vibe-music-data/users/u.jpg")).isEqualTo("users/u.jpg");
        assertThat(behindProxy.objectNameOf("http://localhost:9000/vibe-music-data/users/u.jpg")).isEqualTo("users/u.jpg");
    }

    @Test
    void deleteFile_removesTheRightObject_evenWhenTheStoredHostDiffers() throws Exception {
        minioService.deleteFile("http://localhost:9000/vibe-music-data/songs/x-Aaron Carter - Fool's Gold.mp3");

        ArgumentCaptor<RemoveObjectArgs> removed = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(minioClient).removeObject(removed.capture());
        assertThat(removed.getValue().bucket()).isEqualTo("vibe-music-data");
        assertThat(removed.getValue().object()).isEqualTo("songs/x-Aaron Carter - Fool's Gold.mp3");
    }

    @Test
    void deleteFile_leavesFilesOfOtherBucketsAlone() throws Exception {
        minioService.deleteFile("http://localhost:9000/other-bucket/songs/a.mp3");

        verify(minioClient, never()).removeObject(any());
    }
}
