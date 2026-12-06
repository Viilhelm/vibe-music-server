package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.cache.CacheEvictor;
import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.mapper.UserMapper;
import cn.edu.seig.vibemusic.model.dto.UserDTO;
import cn.edu.seig.vibemusic.model.entity.User;
import cn.edu.seig.vibemusic.result.Result;
import cn.edu.seig.vibemusic.util.ThreadLocalUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserServiceImplTest {

    private static final long CURRENT_USER_ID = 1L;
    private static final long OTHER_USER_ID = 2L;

    @Mock
    private UserMapper userMapper;
    @Mock
    private CacheEvictor cacheEvictor;
    @InjectMocks
    private UserServiceImpl userService;

    @AfterEach
    void clearLoginUser() {
        ThreadLocalUtil.remove();
    }

    @Test
    void updateUserInfo_updatesCurrentUser_evenIfRequestBodyNamesAnotherUser() {
        // 登录拦截器写入的当前用户
        ThreadLocalUtil.set(Map.<String, Object>of(JwtClaimsConstant.USER_ID, CURRENT_USER_ID));
        when(userMapper.updateById(any(User.class))).thenReturn(1);

        // 请求体里伪造成另一个用户的 ID
        UserDTO request = new UserDTO();
        request.setUserId(OTHER_USER_ID);
        request.setUsername("attacker");
        request.setEmail("attacker@evil.local");

        Result result = userService.updateUserInfo(request);

        ArgumentCaptor<User> updated = ArgumentCaptor.forClass(User.class);
        verify(userMapper).updateById(updated.capture());
        assertThat(updated.getValue().getUserId()).isEqualTo(CURRENT_USER_ID);
        assertThat(updated.getValue().getEmail()).isEqualTo("attacker@evil.local");
        assertThat(result.getCode()).isZero();
    }
}
