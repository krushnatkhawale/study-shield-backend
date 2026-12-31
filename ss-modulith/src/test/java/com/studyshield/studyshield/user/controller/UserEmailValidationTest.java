package com.studyshield.studyshield.user.controller;

import com.studyshield.studyshield.user.dto.auth.SignInRequest;
import com.studyshield.studyshield.user.entity.User;
import com.studyshield.studyshield.user.repository.UserRepository;
import com.studyshield.studyshield.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** FEAT-1793560481380: user and admin-user create and update require a well-formed email. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:UserEmailValidationTest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UserEmailValidationTest {

    private static final String CALLER = "caller@example.com";
    private static final String PASSWORD = "emailTest123";
    private static final String USERS = "/api/v1/users";
    private static final String ADMINS = "/api/v1/admin-users";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserService userService;
    @Autowired private UserRepository userRepository;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        userRepository.deleteAll();
        userService.createAdminUser(CALLER, PASSWORD, "Caller", null, true);
        MockHttpServletResponse r = signIn("/api/auth/admin-signin", CALLER);
        assertThat(r.getStatus()).isEqualTo(200);
        token = objectMapper.readTree(r.getContentAsString()).get("sessionId").asText();
    }

    @AfterEach
    void tearDown() {
        userRepository.deleteAll();
    }

    @ParameterizedTest
    @ValueSource(strings = {USERS, ADMINS})
    void createRejectsMalformedAndBlankEmailsWithoutStoringUsers(String endpoint) throws Exception {
        long before = userRepository.count();

        assertRejected(send(post(endpoint), endpoint, "not-an-email", "New user"),
                "POST " + endpoint, "not-an-email", "email: Must be a valid email address");
        assertRejected(send(post(endpoint), endpoint, "", "New user"),
                "POST " + endpoint, "", "email: Email is required");

        assertThat(userRepository.count()).isEqualTo(before);
        assertThat(userRepository.existsByEmail("not-an-email")).isFalse();
        assertThat(userRepository.existsByEmail("")).isFalse();

        String signInPath = endpoint.equals(ADMINS) ? "/api/auth/admin-signin" : "/api/auth/signin";
        assertThat(signIn(signInPath, "not-an-email").getStatus()).isGreaterThanOrEqualTo(400);
        assertThat(signIn(signInPath, "").getStatus()).isGreaterThanOrEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {USERS, ADMINS})
    void createAcceptsValidEmail(String endpoint) throws Exception {
        long before = userRepository.count();
        MockHttpServletResponse r = send(post(endpoint), endpoint, "parent@example.com", "New user");
        record("POST " + endpoint, "parent@example.com", r);

        assertThat(r.getStatus()).isEqualTo(201);
        assertThat(userRepository.count()).isEqualTo(before + 1);
        assertThat(userRepository.existsByEmail("parent@example.com")).isTrue();
        String signInPath = endpoint.equals(ADMINS) ? "/api/auth/admin-signin" : "/api/auth/signin";
        assertThat(signIn(signInPath, "parent@example.com").getStatus()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {USERS, ADMINS})
    void updateRejectsMalformedAndBlankEmailsAndAcceptsValidEmail(String endpoint) throws Exception {
        MockHttpServletResponse created = send(post(endpoint), endpoint, "parent@example.com", "Original");
        assertThat(created.getStatus()).isEqualTo(201);
        long id = objectMapper.readTree(created.getContentAsString()).get("id").asLong();
        long before = userRepository.count();
        String path = endpoint + "/" + id;

        assertRejected(send(put(path), endpoint, "not-an-email", "Changed"),
                "PUT " + endpoint + "/{id}", "not-an-email", "email: Must be a valid email address");
        assertRejected(send(put(path), endpoint, "", "Changed"),
                "PUT " + endpoint + "/{id}", "", "email: Email is required");

        User unchanged = userRepository.findById(id).orElseThrow();
        assertThat(unchanged.getEmail()).isEqualTo("parent@example.com");
        assertThat(unchanged.getName()).isEqualTo("Original");
        assertThat(userRepository.count()).isEqualTo(before);

        MockHttpServletResponse updated = send(put(path), endpoint, "updated@example.com", "Changed");
        record("PUT " + endpoint + "/{id}", "updated@example.com", updated);
        assertThat(updated.getStatus()).isEqualTo(200);
        assertThat(userRepository.findById(id).orElseThrow().getEmail()).isEqualTo("updated@example.com");
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, String endpoint,
                                         String email, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("password", PASSWORD);
        body.put("name", name);
        body.put("active", true);
        if (endpoint.equals(USERS)) body.put("role", User.UserRole.PARENT.name());
        return mockMvc.perform(request.header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse signIn(String path, String loginId) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new SignInRequest(loginId, PASSWORD))))
                .andReturn().getResponse();
    }

    private void assertRejected(MockHttpServletResponse r, String request, String email, String message)
            throws Exception {
        record(request, email, r);
        assertThat(r.getStatus()).isEqualTo(400);
        var json = objectMapper.readTree(r.getContentAsString());
        assertThat(json.get("status").asInt()).isEqualTo(400);
        assertThat(json.get("message").asText()).isEqualTo(message);
    }

    private void record(String request, String email, MockHttpServletResponse r) throws Exception {
        String content = r.getContentAsString();
        var json = content.isEmpty() ? null : objectMapper.readTree(content);
        String detail = json != null && json.has("message") ? json.get("message").asText()
                : json != null && json.has("email") ? "stored " + json.get("email").asText() : "";
        System.out.printf("EMAIL-EVIDENCE | %s | email=\"%s\" | HTTP %d | users=%d | %s%n",
                request, email, r.getStatus(), userRepository.count(), detail);
    }
}
