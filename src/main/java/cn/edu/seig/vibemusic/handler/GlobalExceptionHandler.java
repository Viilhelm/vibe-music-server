package cn.edu.seig.vibemusic.handler;

import cn.edu.seig.vibemusic.constant.MessageConstant;
import cn.edu.seig.vibemusic.result.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.sql.SQLIntegrityConstraintViolationException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 全局异常处理：保留真实的 HTTP 状态码，响应体统一为 {@link Result}。
 * <ul>
 *   <li>Spring MVC 自身的异常（参数错误 400、接口不存在 404、方法不支持 405、文件过大 413 等）由父类
 *       {@link ResponseEntityExceptionHandler} 识别状态码，这里只把响应体换成 Result；</li>
 *   <li>数据完整性异常（唯一键冲突、外键约束）按业务错误返回；</li>
 *   <li>其余未处理的异常返回 500，日志记完整堆栈，但不把异常信息（SQL、内部地址等）返回给客户端。</li>
 * </ul>
 * 以前没有兜底处理，异常会被转发到 /error，再被登录拦截器拦下，客户端看到的全是 401/403。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Pattern DUPLICATE_ENTRY_PATTERN = Pattern.compile("Duplicate entry '(.+?)' for key '(.+?)'");

    /**
     * 处理数据完整性异常（唯一键冲突、外键约束）
     * <p>
     * Spring 先按最外层异常的类型找处理方法，找不到才看 cause。数据库异常经过 MyBatis/Spring 翻译后，
     * 最外层是 DataIntegrityViolationException，SQLIntegrityConstraintViolationException 只是它的 cause；
     * 只声明后者的话，最外层会先匹配到兜底的 Exception 处理方法，这里就永远不会被调用。
     */
    @ExceptionHandler({DataIntegrityViolationException.class, SQLIntegrityConstraintViolationException.class})
    public Result handleDataIntegrityViolation(Exception ex) {
        String sqlMessage = String.valueOf(NestedExceptionUtils.getMostSpecificCause(ex).getMessage());
        log.error("SQL异常：{}", sqlMessage, ex);
        Matcher matcher = DUPLICATE_ENTRY_PATTERN.matcher(sqlMessage);
        if (matcher.find()) {
            return Result.error(matcher.group(2) + " " + MessageConstant.ALREADY_EXISTS);
        }
        return Result.error(MessageConstant.UNKNOWN_ERROR);
    }

    /**
     * 处理参数校验异常：400，返回每个字段的校验信息
     */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        log.warn("参数校验异常：{}", ex.getMessage());
        String errorMessage = ex.getBindingResult().getFieldErrors().stream()
                .map(fieldError -> fieldError.getField() + ": " + fieldError.getDefaultMessage())
                .reduce((msg1, msg2) -> msg1 + "; " + msg2)
                .orElse("参数校验失败");
        return super.handleExceptionInternal(ex, Result.error(errorMessage), headers, status, request);
    }

    /**
     * 其余 Spring MVC 异常：保留父类给出的状态码和响应头（比如 405 的 Allow），响应体换成 Result
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        log.warn("请求处理失败 [{}]：{}", statusCode.value(), ex.getMessage());
        return super.handleExceptionInternal(ex, Result.error(messageFor(statusCode)), headers, statusCode, request);
    }

    /**
     * 处理其他未知异常：500
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result> handleUnexpectedException(Exception ex) {
        log.error("未处理的异常：{}", ex.getMessage(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Result.error(MessageConstant.SERVER_ERROR));
    }

    private static String messageFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> MessageConstant.BAD_REQUEST;
            case 404 -> MessageConstant.API_NOT_FOUND;
            case 405 -> MessageConstant.METHOD_NOT_ALLOWED;
            case 413 -> MessageConstant.FILE_TOO_LARGE;
            case 415 -> MessageConstant.UNSUPPORTED_MEDIA_TYPE;
            default -> status.is5xxServerError() ? MessageConstant.SERVER_ERROR : MessageConstant.REQUEST_FAILED;
        };
    }
}
