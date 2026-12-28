
package com.studyshield.studyshield.content.security;

import com.studyshield.studyshield.content.repository.QuestionRepository;
import com.studyshield.studyshield.user.dto.UserRequest;
import com.studyshield.studyshield.user.entity.User;
import com.studyshield.studyshield.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * FEAT-1793562293589: question writes are ADMIN-only. A parent token gets 403 on create,
 * bulk create, load, update, delete, and assign-quiz, and the question count does not change.
 * An admin token can still load, with the existing skip-duplicates behavior.
 * The Nursery bundle a parent fetches keeps the same question texts after a parent login.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:QuestionWriteAdminOnlyTest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class QuestionWriteAdminOnlyTest {

    private static final String PARENT_EMAIL = "parent.bank@test.com";
    private static final String PARENT_PASSWORD = "parentPass123";
    private static final String ADMIN_EMAIL = "admin.bank@test.com";
    private static final String ADMIN_PASSWORD = "adminPass123";

    /** The hardcoded Trial bank the mobile app used to send after login (className Trial maps to Nursery). */
    private static final String TRIAL_BANK = """
            [
              {"boardCode":"ALL","className":"Trial","subject":"Math","questionText":"Trial seed: How many fingers are on one hand?","questionType":"SINGLE_CHOICE","correctAnswer":"5","options":["5","4","6","10"],"orderIndex":0},
              {"boardCode":"ALL","className":"Trial","subject":"EVS","questionText":"Trial seed: Which animal says 'meow'?","questionType":"SINGLE_CHOICE","correctAnswer":"Cat","options":["Cat","Dog","Cow","Lion"],"orderIndex":1},
              {"boardCode":"ALL","className":"Trial","subject":"English","questionText":"Trial seed: Which letter comes after A?","questionType":"SINGLE_CHOICE","correctAnswer":"B","options":["B","C","Z","A"],"orderIndex":2}
            ]
            """;

    /** Curated-style Nursery questions, loaded by the admin so the test database has a Nursery bundle. */
    private static final String NURSERY_SEED = """
            [
              {"boardCode":"ALL","className":"Nursery","subject":"Math","questionText":"Curated nursery: What is 1 + 1?","questionType":"SINGLE_CHOICE","correctAnswer":"2","options":["2","1","3","4"],"orderIndex":0},
              {"boardCode":"ALL","className":"Nursery","subject":"Math","questionText":"Curated nursery: Which number comes after 3?","questionType":"SINGLE_CHOICE","correctAnswer":"4","options":["4","2","5","3"],"orderIndex":1},
              {"boardCode":"ALL","className":"Nursery","subject":"EVS","questionText":"Curated nursery: We see with our eyes?","questionType":"SINGLE_CHOICE","correctAnswer":"Eyes","options":["Eyes","Nose","Ears","Feet"],"orderIndex":2}
            ]
            """;

    private static final String NURSERY_SEED_MARKER = "Curated nursery: What is 1 + 1?";

    private static final String ADMIN_LOAD = """
            [
              {"boardCode":"ALL","className":"Class 3","subject":"Math","questionText":"Admin load check: 7 + 5 = ?","questionType":"SINGLE_CHOICE","correctAnswer":"12","options":["12","11","13","10"],"orderIndex":0},
              {"boardCode":"ALL","className":"Class 3","subject":"Math","questionText":"Admin load check: 9 - 4 = ?","questionType":"SINGLE_CHOICE","correctAnswer":"5","options":["5","4","6","3"],"orderIndex":1}
            ]
            """;

    @Autowired private MockMvc mockMvc;
    @Autowired private UserService userService;
    @Autowired private QuestionRepository questionRepository;
    @Autowired private com.studyshield.studyshield.content.repository.ClassLevelRepository classLevelRepository;
    private final ObjectMapper mapper = new ObjectMapper();

    private String parentToken;
    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        if (!userService.existsByEmail(PARENT_EMAIL)) {
            userService.create(new UserRequest(PARENT_EMAIL, PARENT_PASSWORD, "Parent Bank",
                    null, User.UserRole.PARENT.name(), null, true));
        }
        if (!userService.existsByEmail(ADMIN_EMAIL)) {
            userService.createAdminUser(ADMIN_EMAIL, ADMIN_PASSWORD, "Admin Bank", null, true);
        }
        parentToken = signIn(PARENT_EMAIL, PARENT_PASSWORD, "/api/auth/signin");
        adminToken = signIn(ADMIN_EMAIL, ADMIN_PASSWORD, "/api/auth/admin-signin");
        ensureAcademicStructureAndNurserySeed();
    }

    /**
     * The test database is shared by all test classes. Other classes may already have loaded the
     * academic structure (then the initialize-only load answers 409), or purged it (then it must be
     * loaded again). Accept both, and seed the Nursery questions only when they are missing.
     * Nothing here purges shared tables.
     */
    private void ensureAcademicStructureAndNurserySeed() throws Exception {
        int loadStatus = mockMvc.perform(post("/api/v1/academic-structure/load/all")
                        .header("Authorization", bearer(adminToken)))
                .andReturn().getResponse().getStatus();
        assertThat(loadStatus).as("academic-structure load: 200 when empty, 409 when already loaded")
                .isIn(200, 409);
        assertThat(classLevelRepository.count()).as("academic structure present").isGreaterThan(0);

        boolean nurserySeeded = questionRepository.findAll().stream()
                .anyMatch(q -> NURSERY_SEED_MARKER.equals(q.getQuestionText()));
        if (!nurserySeeded) {
            mockMvc.perform(post("/api/v1/questions/load").header("Authorization", bearer(adminToken))
                            .contentType(MediaType.APPLICATION_JSON).content(NURSERY_SEED))
                    .andExpect(status().isCreated());
        }
    }

    /**
     * The test database is shared across test classes, and UserTypeEnforcementTest counts admin
     * accounts, so remove the accounts this class created.
     */
    @org.junit.jupiter.api.AfterAll
    static void removeTestAccounts(@Autowired UserService users) {
        for (String email : List.of(PARENT_EMAIL, ADMIN_EMAIL)) {
            if (users.existsByEmail(email)) {
                users.delete(users.findByEmail(email).getId());
            }
        }
    }

    @Test
    void parentTokenIsForbiddenOnEveryQuestionWriteAndCountIsUnchanged() throws Exception {
        long existingId = anyQuestionId();
        long quizId = quizIdOf(existingId);
        long before = questionRepository.count();

        String question = "{\"questionText\":\"Parent write attempt\",\"questionType\":\"SINGLE_CHOICE\","
                + "\"options\":[{\"id\":\"A\",\"text\":\"A\"},{\"id\":\"B\",\"text\":\"B\"}],"
                + "\"correctAnswers\":[\"A\"],\"quizId\":" + quizId + ",\"blacklisted\":false,\"orderIndex\":0}";

        mockMvc.perform(post("/api/v1/questions").header("Authorization", bearer(parentToken))
                        .contentType(MediaType.APPLICATION_JSON).content(question))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/questions/bulk").header("Authorization", bearer(parentToken))
                        .contentType(MediaType.APPLICATION_JSON).content("[" + question + "]"))
                .andExpect(status().isForbidden());
        // Failure case: a parent token that still sends the trial bank.
        mockMvc.perform(post("/api/v1/questions/load").header("Authorization", bearer(parentToken))
                        .contentType(MediaType.APPLICATION_JSON).content(TRIAL_BANK))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/v1/questions/{id}", existingId).header("Authorization", bearer(parentToken))
                        .contentType(MediaType.APPLICATION_JSON).content(question))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/questions/{id}", existingId).header("Authorization", bearer(parentToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/questions/{id}/assign-quiz", existingId).header("Authorization", bearer(parentToken))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quizId\":" + quizId + "}"))
                .andExpect(status().isForbidden());

        assertThat(questionRepository.count()).as("question count after parent writes").isEqualTo(before);
        assertThat(questionRepository.existsById(existingId)).as("question not deleted").isTrue();
    }

    @Test
    void adminTokenCanStillLoadAndDuplicatesAreSkipped() throws Exception {
        MvcResult first = mockMvc.perform(post("/api/v1/questions/load").header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content(ADMIN_LOAD))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode firstBody = mapper.readTree(first.getResponse().getContentAsString());
        long afterFirst = questionRepository.count();

        MvcResult second = mockMvc.perform(post("/api/v1/questions/load").header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content(ADMIN_LOAD))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode secondBody = mapper.readTree(second.getResponse().getContentAsString());

        assertThat(secondBody.path("questionsCreated").asInt()).isZero();
        assertThat(secondBody.path("questionsSkipped").asInt()).isEqualTo(2);
        assertThat(questionRepository.count()).isEqualTo(afterFirst);
        assertThat(firstBody.path("questionsCreated").asInt() + firstBody.path("questionsSkipped").asInt()).isEqualTo(2);
    }

    @Test
    void adminTokenCanStillCreateUpdateAssignAndDelete() throws Exception {
        long existingId = anyQuestionId();
        long quizId = quizIdOf(existingId);
        String question = "{\"questionText\":\"Admin write check\",\"questionType\":\"SINGLE_CHOICE\","
                + "\"options\":[{\"id\":\"A\",\"text\":\"A\"},{\"id\":\"B\",\"text\":\"B\"}],"
                + "\"correctAnswers\":[\"A\"],\"quizId\":" + quizId + ",\"blacklisted\":false,\"orderIndex\":0}";

        MvcResult created = mockMvc.perform(post("/api/v1/questions").header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content(question))
                .andExpect(status().isCreated())
                .andReturn();
        long newId = mapper.readTree(created.getResponse().getContentAsString()).path("id").asLong();

        mockMvc.perform(put("/api/v1/questions/{id}", newId).header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(question.replace("Admin write check", "Admin write check updated")))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/questions/{id}/assign-quiz", newId).header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quizId\":" + quizId + "}"))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/questions/{id}", newId).header("Authorization", bearer(adminToken)))
                .andExpect(status().isNoContent());
    }

    @Test
    void parentCanStillReadQuestionsAndRequestQuizBundles() throws Exception {
        mockMvc.perform(get("/api/v1/questions").header("Authorization", bearer(parentToken)))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/quiz-bundles").header("Authorization", bearer(parentToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"className\":\"Nursery\",\"boardCode\":\"all\",\"language\":\"English\",\"deviceId\":\"parent-bundle-device\",\"allowPartial\":false}"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    void nurseryBundleTextsAreUnchangedAfterParentLoginAndRejectedTrialLoad() throws Exception {
        List<String> before = nurseryBundleTexts(parentToken);

        // Parent signs in again, then (an older app) still tries to seed the Trial bank.
        String parentAgain = signIn(PARENT_EMAIL, PARENT_PASSWORD, "/api/auth/signin");
        mockMvc.perform(post("/api/v1/questions/load").header("Authorization", bearer(parentAgain))
                        .contentType(MediaType.APPLICATION_JSON).content(TRIAL_BANK))
                .andExpect(status().isForbidden());

        List<String> after = nurseryBundleTexts(parentAgain);
        assertThat(before).isNotEmpty();
        assertThat(after).containsExactlyInAnyOrderElementsOf(before);
        assertThat(after).noneMatch(t -> t.startsWith("Trial seed:"));
    }

    private List<String> nurseryBundleTexts(String token) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/quiz-bundles").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"className\":\"Nursery\",\"boardCode\":\"all\",\"language\":\"English\",\"deviceId\":\"nursery-device\",\"allowPartial\":false}"))
                .andExpect(status().is2xxSuccessful())
                .andReturn();
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString());
        List<String> texts = new ArrayList<>();
        for (JsonNode quiz : body.path("quizzes")) {
            for (JsonNode q : quiz.path("questions")) {
                texts.add(q.path("questionText").asText());
            }
        }
        return texts;
    }

    private long anyQuestionId() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/questions").header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode all = mapper.readTree(result.getResponse().getContentAsString());
        assertThat(all.size()).as("seeded questions").isGreaterThan(0);
        return all.get(0).path("id").asLong();
    }

    private long quizIdOf(long questionId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/questions/{id}", questionId).header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode q = mapper.readTree(result.getResponse().getContentAsString());
        JsonNode quizId = q.path("quizId");
        if (quizId.isMissingNode() || quizId.isNull()) {
            quizId = q.path("quiz").path("id");
        }
        assertThat(quizId.asLong()).as("quiz id of question " + questionId + " in " + q).isGreaterThan(0);
        return quizId.asLong();
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private String signIn(String email, String password, String path) throws Exception {
        MvcResult result = mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return mapper.readTree(result.getResponse().getContentAsString()).path("sessionId").asText();
    }
}
