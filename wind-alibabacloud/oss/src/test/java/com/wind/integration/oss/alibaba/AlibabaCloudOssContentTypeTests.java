package com.wind.integration.oss.alibaba;

import com.aliyun.oss.ClientConfiguration;
import com.wind.common.exception.BaseException;
import com.wind.integration.alibaba.credentials.AlibabaCloudCredentialsFactory;
import com.wind.integration.oss.BucketOperationsTemplate;
import com.wind.integration.oss.DefaultBucketOperationsTemplate;
import com.wind.integration.oss.WindOssClient;
import com.wind.integration.oss.model.WindOssFile;
import org.apache.http.HttpEntityEnclosingRequest;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.protocol.HttpContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 在 HTTP 边界验证标准内容类型、用户元数据和旧上传契约，不连接真实 OSS。
 *
 * @author wuxp
 * @since 2026-12-15
 */
class AlibabaCloudOssContentTypeTests {

    private static final byte[] CONTENT = "%PDF-1.7\nfixture".getBytes(StandardCharsets.UTF_8);

    @Test
    void testExplicitContentTypeOverridesFilenameHint() throws Exception {
        try (RecordingOssTransport transport = new RecordingOssTransport();
             AlibabaCloudOssClient client = client()) {
            WindOssFile file = client.uploadFile("test-bucket", "document.txt", new ByteArrayInputStream(CONTENT),
                    "application/pdf", Map.of("purpose", "verified", "Content-Type", "custom-value"));

            HttpUriRequest request = transport.uploadRequest();
            Assertions.assertEquals("application/pdf", request.getFirstHeader("Content-Type").getValue());
            Assertions.assertEquals("verified", request.getFirstHeader("x-oss-meta-purpose").getValue());
            Assertions.assertEquals("custom-value", request.getFirstHeader("x-oss-meta-Content-Type").getValue());
            Assertions.assertArrayEquals(CONTENT, transport.uploadedContent);
            Assertions.assertEquals("application/pdf", file.getContentType());
            Assertions.assertEquals("document.txt", file.getKey());
        }
    }

    @Test
    void testBucketTemplatePreservesExplicitContentTypeAndResult() throws Exception {
        try (RecordingOssTransport transport = new RecordingOssTransport();
             AlibabaCloudOssClient client = client()) {
            BucketOperationsTemplate template = new DefaultBucketOperationsTemplate(client, "test-bucket");
            WindOssFile file = template.uploadFile("document.txt", new ByteArrayInputStream(CONTENT), "application/pdf", Map.of());

            Assertions.assertEquals("application/pdf", transport.uploadRequest().getFirstHeader("Content-Type").getValue());
            Assertions.assertArrayEquals(CONTENT, transport.uploadedContent);
            Assertions.assertEquals("application/pdf", file.getContentType());
            Assertions.assertEquals("document.txt", file.getKey());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testLegacyUploadStillInfersContentTypeFromFilename(boolean nullMetadata) throws Exception {
        try (RecordingOssTransport transport = new RecordingOssTransport();
             AlibabaCloudOssClient client = client()) {
            BucketOperationsTemplate template = new DefaultBucketOperationsTemplate(client, "test-bucket");
            Map<String, String> metadata = nullMetadata ? null : Map.of("purpose", "legacy");
            WindOssFile file = template.uploadFile("document.txt", new ByteArrayInputStream(CONTENT), metadata);

            Assertions.assertEquals("text/plain", transport.uploadRequest().getFirstHeader("Content-Type").getValue());
            Assertions.assertEquals("text/plain", file.getContentType());
            Assertions.assertArrayEquals(CONTENT, transport.uploadedContent);
            if (nullMetadata) {
                Assertions.assertNull(transport.uploadRequest().getFirstHeader("x-oss-meta-purpose"));
            } else {
                Assertions.assertEquals("legacy", transport.uploadRequest().getFirstHeader("x-oss-meta-purpose").getValue());
            }
        }
    }

    @Test
    void testBlankExplicitContentTypeFailsBeforeRemoteUpload() throws Exception {
        try (RecordingOssTransport transport = new RecordingOssTransport();
             AlibabaCloudOssClient client = client()) {
            Assertions.assertThrows(BaseException.class,
                    () -> client.uploadFile("test-bucket", "document.txt", new ByteArrayInputStream(CONTENT), " ", Map.of()));
            Assertions.assertTrue(transport.requests.isEmpty());
        }
    }

    @Test
    void testLegacyImplementationsRejectUnsupportedExplicitContentType() {
        WindOssClient client = Mockito.mock(WindOssClient.class, Mockito.CALLS_REAL_METHODS);
        BucketOperationsTemplate template = Mockito.mock(BucketOperationsTemplate.class, Mockito.CALLS_REAL_METHODS);

        Assertions.assertThrows(UnsupportedOperationException.class,
                () -> client.uploadFile("test-bucket", "document.txt", new ByteArrayInputStream(CONTENT), "application/pdf", Map.of()));
        Assertions.assertThrows(UnsupportedOperationException.class,
                () -> template.uploadFile("document.txt", new ByteArrayInputStream(CONTENT), "application/pdf", Map.of()));
    }

    private AlibabaCloudOssClient client() {
        return AlibabaCloudOssClient.withCredential(AlibabaCloudCredentialsFactory.accessKey("test-id", "test-secret"),
                "https://oss-cn-hangzhou.aliyuncs.com", new ClientConfiguration());
    }

    private static final class RecordingOssTransport implements AutoCloseable {

        private final List<HttpUriRequest> requests = new ArrayList<>();

        private final MockedStatic<HttpClients> clients;

        private byte[] uploadedContent;

        private String storedContentType;

        private RecordingOssTransport() throws Exception {
            CloseableHttpClient http = Mockito.mock(CloseableHttpClient.class);
            Mockito.when(http.execute(Mockito.any(HttpUriRequest.class), Mockito.any(HttpContext.class))).thenAnswer(invocation -> {
                HttpUriRequest request = invocation.getArgument(0);
                requests.add(request);
                if ("PUT".equals(request.getMethod())) {
                    storedContentType = request.getFirstHeader("Content-Type").getValue();
                    uploadedContent = ((HttpEntityEnclosingRequest) request).getEntity().getContent().readAllBytes();
                }
                return new OssResponse(storedContentType);
            });
            clients = Mockito.mockStatic(HttpClients.class);
            clients.when(HttpClients::custom).thenAnswer(invocation -> {
                HttpClientBuilder builder = Mockito.spy(HttpClientBuilder.create());
                Mockito.doReturn(http).when(builder).build();
                return builder;
            });
        }

        private HttpUriRequest uploadRequest() {
            return requests.stream().filter(request -> "PUT".equals(request.getMethod())).findFirst().orElseThrow();
        }

        @Override
        public void close() {
            clients.close();
        }
    }

    private static final class OssResponse extends BasicHttpResponse implements CloseableHttpResponse {

        private OssResponse(String contentType) {
            super(HttpVersion.HTTP_1_1, 200, "OK");
            setHeader("x-oss-request-id", "test-request");
            setHeader("ETag", "\"test-etag\"");
            setHeader("Content-Type", contentType);
            setHeader("Content-Length", Integer.toString(CONTENT.length));
        }

        @Override
        public void close() {
        }
    }
}
