package cn.edu.seig.vibemusic.handler;

import cn.edu.seig.vibemusic.constant.MessageConstant;
import cn.edu.seig.vibemusic.result.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 每类异常都要以真实的 HTTP 状态码返回，响应体是项目统一的 Result（code = 1），
 * 而且服务端内部信息（SQL、内部地址）不能出现在响应里。
 */
class GlobalExceptionHandlerTest {

    @RestController
    static class FailingController {
        @GetMapping("/boom")
        Result boom() {
            throw new IllegalStateException("文件上传失败：Failed to connect to /10.0.0.5:9000");
        }

        @GetMapping("/db-error")
        Result dbError() {
            throw new UncategorizedSQLException("update tb_genre", "INSERT INTO tb_genre ...", new SQLException("injected failure", "45000"));
        }

        /** 真实调用链里的样子：MyBatis/Spring 翻译后的异常在外层，驱动抛出的 SQL 异常是 cause */
        @GetMapping("/duplicate")
        Result duplicate() {
            throw new DuplicateKeyException("### Error updating database",
                    new SQLIntegrityConstraintViolationException("Duplicate entry 'alice' for key 'uk_username'"));
        }

        @GetMapping("/foreign-key")
        Result foreignKey() {
            throw new DataIntegrityViolationException("### Error updating database",
                    new SQLIntegrityConstraintViolationException("Cannot add or update a child row: a foreign key constraint fails"));
        }

        @GetMapping("/duplicate-unwrapped")
        Result duplicateUnwrapped() throws SQLIntegrityConstraintViolationException {
            throw new SQLIntegrityConstraintViolationException("Duplicate entry 'x' for key 'uk_x'");
        }

        @PostMapping("/body")
        Result body(@RequestBody @Valid Body body) {
            return Result.success();
        }

        @GetMapping("/typed/{id}")
        Result typed(@PathVariable("id") Long id) {
            return Result.success();
        }

        @GetMapping("/param")
        Result param(@RequestParam("status") Integer status) {
            return Result.success();
        }

        @GetMapping("/upload")
        Result upload() {
            throw new MaxUploadSizeExceededException(1024);
        }
    }

    @Data
    static class Body {
        @NotBlank(message = "不能为空")
        private String name;
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new FailingController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    // ---------------------------------------------------------------- 服务端错误：500，不泄露内部信息

    @Test
    void unexpectedException_is500_withAGenericMessage() throws Exception {
        expectError(mvc.perform(get("/boom")), 500, MessageConstant.SERVER_ERROR)
                .andExpect(content().string(not(containsString("10.0.0.5"))));
    }

    @Test
    void databaseFailure_is500_andDoesNotLeakSql() throws Exception {
        expectError(mvc.perform(get("/db-error")), 500, MessageConstant.SERVER_ERROR)
                .andExpect(content().string(not(containsString("tb_genre"))))
                .andExpect(content().string(not(containsString("injected failure"))));
    }

    // ---------------------------------------------------------------- 数据完整性：仍是业务错误，不能被兜底处理器抢走

    @Test
    void duplicateKey_wrappedByMyBatis_stillSaysWhichKeyExists() throws Exception {
        expectError(mvc.perform(get("/duplicate")), 200, "uk_username " + MessageConstant.ALREADY_EXISTS);
    }

    @Test
    void duplicateKey_unwrapped_stillSaysWhichKeyExists() throws Exception {
        expectError(mvc.perform(get("/duplicate-unwrapped")), 200, "uk_x " + MessageConstant.ALREADY_EXISTS);
    }

    @Test
    void foreignKeyViolation_isABusinessError_not500() throws Exception {
        expectError(mvc.perform(get("/foreign-key")), 200, MessageConstant.UNKNOWN_ERROR);
    }

    // ---------------------------------------------------------------- 请求本身有问题：对应的 4xx

    @Test
    void malformedJson_is400() throws Exception {
        expectError(mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{")), 400, MessageConstant.BAD_REQUEST);
    }

    @Test
    void failedValidation_is400_withFieldMessages() throws Exception {
        expectError(mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"\"}")), 400, "name: 不能为空");
    }

    @Test
    void pathVariableOfTheWrongType_is400() throws Exception {
        expectError(mvc.perform(get("/typed/abc")), 400, MessageConstant.BAD_REQUEST);
    }

    @Test
    void missingRequestParameter_is400() throws Exception {
        expectError(mvc.perform(get("/param")), 400, MessageConstant.BAD_REQUEST);
    }

    @Test
    void wrongHttpMethod_is405_andSaysWhichMethodsAreAllowed() throws Exception {
        expectError(mvc.perform(post("/boom")), 405, MessageConstant.METHOD_NOT_ALLOWED)
                .andExpect(header().string("Allow", "GET"));
    }

    @Test
    void unsupportedContentType_is415() throws Exception {
        expectError(mvc.perform(post("/body").contentType(MediaType.TEXT_PLAIN).content("x")), 415, MessageConstant.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void uploadOverTheLimit_is413() throws Exception {
        expectError(mvc.perform(get("/upload")), 413, MessageConstant.FILE_TOO_LARGE);
    }

    @Test
    void unknownEndpoint_is404() throws Exception {
        expectError(mvc.perform(get("/no-such-endpoint")), 404, MessageConstant.API_NOT_FOUND);
    }

    private static ResultActions expectError(ResultActions actions, int httpStatus, String message) throws Exception {
        return actions.andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value(message));
    }
}
