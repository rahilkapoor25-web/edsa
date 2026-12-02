package edsa.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edsa.auth.AccountService;
import edsa.auth.AppUser;

import java.util.List;

import org.hamcrest.Matchers;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Finding one professor in the sign-in list.
 *
 * <p>The page is where accounts are switched off, so the two things worth proving are that a
 * search narrows to the right people and that acting on one of them does not throw the search
 * away — an administrator who has filtered to a name and disabled them should still be looking
 * at that name afterwards, not at two hundred rows again.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccountSearchTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private AccountService accounts;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void aHandfulOfAccounts() {
        jdbc.update("DELETE FROM app_user");
        jdbc.update("DELETE FROM faculty");
        accounts.register("boss@thapar.edu", "administrator-pass", "The Administrator", "ADMIN");
        accounts.createAwaitingPassword("anika.kulkarni@thapar.edu", "Dr Anika Kulkarni", AppUser.PROFESSOR);
        accounts.createAwaitingPassword("arjun.kulkarni@thapar.edu", "Dr Arjun Kulkarni", AppUser.PROFESSOR);
        accounts.createAwaitingPassword("meera.nair@thapar.edu", "Dr Meera Nair", AppUser.SENIOR);
        // A faculty id, so searching by the id from the workbook can be tested too.
        jdbc.update("UPDATE app_user SET faculty_id = 'F15' WHERE email = 'anika.kulkarni@thapar.edu'");
    }

    private List<String> namesMatching(String search) {
        return accounts.matching(search).stream().map(AppUser::displayName).toList();
    }

    @Test
    void anEmptySearchIsEverybody() {
        assertEquals(accounts.all().size(), accounts.matching(null).size());
        assertEquals(accounts.all().size(), accounts.matching("").size());
        assertEquals(accounts.all().size(), accounts.matching("   ").size());
    }

    @Test
    void partOfANameIsEnough() {
        assertEquals(List.of("Dr Meera Nair"), namesMatching("meera"));
        assertEquals(List.of("Dr Meera Nair"), namesMatching("Nair"));
    }

    @Test
    void theSearchIgnoresCaseAndSurroundingSpace() {
        assertEquals(List.of("Dr Meera Nair"), namesMatching("  MEERA  "));
    }

    @Test
    void aSharedSurnameReturnsEverybodyWhoHasIt() {
        assertEquals(List.of("Dr Anika Kulkarni", "Dr Arjun Kulkarni"), namesMatching("kulkarni"));
    }

    @Test
    void anAddressOrAFacultyIdFindsThemToo() {
        assertEquals(List.of("Dr Anika Kulkarni"), namesMatching("anika.kulkarni@"));
        assertEquals(List.of("Dr Anika Kulkarni"), namesMatching("F15"),
                "the workbook gives ids, so an administrator holding one should not have to translate it");
        assertEquals(List.of("Dr Anika Kulkarni"), namesMatching("f15"));
    }

    @Test
    void somebodyWhoIsNotThereMatchesNothing() {
        assertTrue(accounts.matching("Nobody").isEmpty());
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void thePageShowsOnlyTheMatchesAndKeepsTheTermInTheBox() throws Exception {
        mvc.perform(get("/users").param("search", "meera"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("Dr Meera Nair")))
                .andExpect(content().string(Matchers.not(Matchers.containsString("Dr Arjun Kulkarni"))))
                .andExpect(content().string(Matchers.containsString("value=\"meera\"")));
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void withNoSearchEverybodyIsListed() throws Exception {
        mvc.perform(get("/users"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("Dr Meera Nair")))
                .andExpect(content().string(Matchers.containsString("Dr Arjun Kulkarni")));
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void aSearchThatMatchesNobodySaysWhatToDoNext() throws Exception {
        mvc.perform(get("/users").param("search", "Nobody"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("No account matches")));
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void disablingSomebodyReturnsToTheSearchYouWereLookingAt() throws Exception {
        mvc.perform(post("/users/active").with(csrf())
                        .param("email", "meera.nair@thapar.edu")
                        .param("active", "false")
                        .param("search", "meera"))
                .andExpect(redirectedUrl("/users?search=meera"));

        assertFalse(accounts.find("meera.nair@thapar.edu").orElseThrow().active());
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void actingWithNoSearchGoesBackToThePlainList() throws Exception {
        mvc.perform(post("/users/active").with(csrf())
                        .param("email", "meera.nair@thapar.edu")
                        .param("active", "false"))
                .andExpect(redirectedUrl("/users"));
    }

    /**
     * A name with an ampersand or a space in it has to survive the round trip, or the redirect
     * would cut the term short and silently widen the list the administrator is acting on.
     */
    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void aSearchTermWithAwkwardCharactersIsEncodedOnTheWayBack() throws Exception {
        mvc.perform(post("/users/active").with(csrf())
                        .param("email", "meera.nair@thapar.edu")
                        .param("active", "false")
                        .param("search", "Nair & Co"))
                .andExpect(redirectedUrl("/users?search=Nair%20%26%20Co"));
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void creatingAnAccountAlsoReturnsToTheSearch() throws Exception {
        mvc.perform(post("/users").with(csrf())
                        .param("email", "new.professor@thapar.edu")
                        .param("displayName", "Dr New Professor")
                        .param("role", "PROFESSOR")
                        .param("search", "kulkarni"))
                .andExpect(redirectedUrl("/users?search=kulkarni"));
    }

    @Test
    @WithMockUser(username = "professor@thapar.edu", roles = "PROFESSOR")
    void aProfessorCannotSearchTheAccountList() throws Exception {
        mvc.perform(get("/users").param("search", "meera")).andExpect(status().isForbidden());
    }
}
