package edsa.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edsa.auth.AccountService;
import edsa.auth.AppUser;
import edsa.auth.RegistrationService;
import edsa.data.FacultyContact;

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
 * Tying an account to the faculty record it belongs to when the addresses do not match.
 *
 * <p>Linking is normally automatic and by email. The case this covers is the one it cannot
 * reach: a workbook row with no address, or an address the professor did not register with.
 * Before there was a way to link by hand, such an account was approved, could sign in, and
 * never got a duty — with nothing anybody could do about it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FacultyLinkTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private AccountService accounts;

    @Autowired
    private RegistrationService registrations;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void aWorkbookAndOneAccount() {
        jdbc.update("DELETE FROM app_user");
        jdbc.update("DELETE FROM faculty");
        accounts.register("boss@thapar.edu", "administrator-pass", "The Administrator", "ADMIN");
        importedFaculty("F15", "Dr Anika Kulkarni", "anika.kulkarni.f15@thapar.edu", "Assistant Professor");
        importedFaculty("F20", "Dr Ananya Khan", null, "Professor");
        importedFaculty("F22", "Dr Rohan Das", "rohan.das.f22@thapar.edu", "Associate Professor");
    }

    private void importedFaculty(String id, String name, String email, String post) {
        jdbc.update("INSERT INTO faculty (id, name, email, department, available, post) "
                + "VALUES (?, ?, ?, 'CSE', TRUE, ?)", id, name, email, post);
    }

    private AppUser accountFor(String email) {
        return accounts.find(email).orElseThrow();
    }

    private List<String> unclaimedIds() {
        return registrations.unclaimedRecords().stream().map(FacultyContact::id).toList();
    }

    // ----- who is missing ----------------------------------------------------------

    @Test
    void everyImportedRecordWithNoAccountIsListed() {
        assertEquals(List.of("F15", "F20", "F22"), unclaimedIds());
    }

    @Test
    void aRecordDropsOffTheListOnceSomebodyHoldsIt() {
        AppUser anika = accounts.createAwaitingPassword("anika.k@thapar.edu", "Dr Anika Kulkarni",
                AppUser.PROFESSOR);
        registrations.linkToRecord(anika.id(), "F15");

        assertEquals(List.of("F20", "F22"), unclaimedIds());
    }

    @Test
    void theMissingListCanBeSearchedToo() {
        assertEquals(List.of("F20"), registrations.unclaimedRecordsMatching("khan").stream()
                .map(FacultyContact::id).toList());
        assertEquals(List.of("F15"), registrations.unclaimedRecordsMatching("F15").stream()
                .map(FacultyContact::id).toList());
        assertTrue(registrations.unclaimedRecordsMatching("nobody").isEmpty());
    }

    // ----- linking by hand ---------------------------------------------------------

    /** The whole point: a different address no longer means no duties for ever. */
    @Test
    void anAccountRegisteredWithADifferentAddressCanStillBeLinked() {
        AppUser anika = accounts.createAwaitingPassword("anika.k@thapar.edu", "Dr Anika Kulkarni",
                AppUser.PROFESSOR);
        assertFalse(anika.isLinkedToFaculty(), "the email does not match, so nothing links it");

        registrations.linkToRecord(anika.id(), "F15");

        assertEquals("F15", accountFor("anika.k@thapar.edu").facultyId());
    }

    @Test
    void aRecordWithNoAddressAtAllCanBeLinked() {
        AppUser ananya = accounts.createAwaitingPassword("ananya.khan@thapar.edu", "Dr Ananya Khan",
                AppUser.PROFESSOR);

        registrations.linkToRecord(ananya.id(), "F20");

        assertEquals("F20", accountFor("ananya.khan@thapar.edu").facultyId());
    }

    @Test
    void theIdIsMatchedWhateverCaseItIsTypedIn() {
        AppUser anika = accounts.createAwaitingPassword("anika.k@thapar.edu", "Dr Anika Kulkarni",
                AppUser.PROFESSOR);

        registrations.linkToRecord(anika.id(), "  f15  ");

        assertEquals("F15", accountFor("anika.k@thapar.edu").facultyId());
    }

    @Test
    void onlyOneAccountMayHoldARecord() {
        AppUser first = accounts.createAwaitingPassword("one@thapar.edu", "One", AppUser.PROFESSOR);
        AppUser second = accounts.createAwaitingPassword("two@thapar.edu", "Two", AppUser.PROFESSOR);
        registrations.linkToRecord(first.id(), "F15");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> registrations.linkToRecord(second.id(), "F15"));
        assertTrue(refused.getMessage().contains("already belongs to One"), refused.getMessage());
    }

    @Test
    void anAccountThatAlreadyHoldsARecordIsNotQuietlyMoved() {
        AppUser anika = accounts.createAwaitingPassword("anika.k@thapar.edu", "Dr Anika Kulkarni",
                AppUser.PROFESSOR);
        registrations.linkToRecord(anika.id(), "F15");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> registrations.linkToRecord(anika.id(), "F22"));
        assertTrue(refused.getMessage().contains("already linked to F15"), refused.getMessage());
        assertEquals("F15", accountFor("anika.k@thapar.edu").facultyId(), "and the old link stands");
    }

    @Test
    void arecordThatIsNotInTheWorkbookIsRefused() {
        AppUser anika = accounts.createAwaitingPassword("anika.k@thapar.edu", "A", AppUser.PROFESSOR);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> registrations.linkToRecord(anika.id(), "F99"));
        assertTrue(refused.getMessage().contains("No imported faculty record has id F99"));
    }

    @Test
    void unlinkingFreesTheRecordForSomebodyElse() {
        AppUser wrong = accounts.createAwaitingPassword("wrong@thapar.edu", "Wrong Person",
                AppUser.PROFESSOR);
        AppUser right = accounts.createAwaitingPassword("right@thapar.edu", "Right Person",
                AppUser.PROFESSOR);
        registrations.linkToRecord(wrong.id(), "F15");

        registrations.unlinkFromRecord(wrong.id());
        registrations.linkToRecord(right.id(), "F15");

        assertFalse(accountFor("wrong@thapar.edu").isLinkedToFaculty());
        assertEquals("F15", accountFor("right@thapar.edu").facultyId());
    }

    @Test
    void unlinkingSomebodyWhoHoldsNoRecordSaysSo() {
        AppUser loose = accounts.createAwaitingPassword("loose@thapar.edu", "Loose", AppUser.PROFESSOR);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> registrations.unlinkFromRecord(loose.id()));
        assertTrue(refused.getMessage().contains("not linked"));
    }

    // ----- through the page --------------------------------------------------------

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void thePageListsWhoHasNotRegistered() throws Exception {
        mvc.perform(get("/users"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("Not registered yet")))
                .andExpect(content().string(Matchers.containsString("Dr Rohan Das")))
                .andExpect(content().string(Matchers.containsString("F22")));
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void anAdministratorLinksFromThePageAndKeepsTheirSearch() throws Exception {
        AppUser anika = accounts.createAwaitingPassword("anika.k@thapar.edu", "Dr Anika Kulkarni",
                AppUser.PROFESSOR);

        mvc.perform(post("/users/{id}/link", anika.id()).with(csrf())
                        .param("facultyId", "F15")
                        .param("search", "anika"))
                .andExpect(redirectedUrl("/users?search=anika"));

        assertEquals("F15", accountFor("anika.k@thapar.edu").facultyId());
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void creatingAnAccountFromAWorkbookRowLinksItAtOnce() throws Exception {
        mvc.perform(post("/users").with(csrf())
                        .param("displayName", "Dr Rohan Das")
                        .param("email", "rohan.das.f22@thapar.edu")
                        .param("facultyId", "F22")
                        .param("role", "SENIOR"))
                .andExpect(redirectedUrl("/users"));

        AppUser created = accountFor("rohan.das.f22@thapar.edu");
        assertEquals("F22", created.facultyId(), "created from the row, so it cannot be mistyped");
        assertEquals("SENIOR", created.role());
        assertFalse(unclaimedIds().contains("F22"), "and it leaves the missing list");
    }

    @Test
    @WithMockUser(username = "boss@thapar.edu", roles = "ADMIN")
    void aFailedLinkStillLeavesAUsableAccountToRepair() throws Exception {
        AppUser holder = accounts.createAwaitingPassword("holder@thapar.edu", "Holder", AppUser.PROFESSOR);
        registrations.linkToRecord(holder.id(), "F15");

        mvc.perform(post("/users").with(csrf())
                        .param("displayName", "Dr Anika Kulkarni")
                        .param("email", "anika.k@thapar.edu")
                        .param("facultyId", "F15"))
                .andExpect(redirectedUrl("/users"));

        AppUser created = accountFor("anika.k@thapar.edu");
        assertFalse(created.isLinkedToFaculty(),
                "the record was taken, so it was not linked — but the account exists and can be linked later");
    }

    @Test
    @WithMockUser(username = "prof@thapar.edu", roles = "PROFESSOR")
    void aProfessorCannotLinkOrUnlinkAnybody() throws Exception {
        mvc.perform(post("/users/1/link").with(csrf()).param("facultyId", "F15"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/users/1/unlink").with(csrf())).andExpect(status().isForbidden());
    }

    /** The automatic email match must still be what happens when the addresses do agree. */
    @Test
    void aMatchingAddressStillLinksWithoutAnybodyBeingAsked() {
        accounts.createAwaitingPassword("anika.kulkarni.f15@thapar.edu", "Dr Anika Kulkarni",
                AppUser.PROFESSOR);

        assertEquals(1, registrations.linkImportedRecords());
        assertEquals("F15", accountFor("anika.kulkarni.f15@thapar.edu").facultyId());
    }
}
