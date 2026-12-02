package edsa.web;

import edsa.auth.AccountService;
import edsa.auth.AppUser;
import edsa.auth.PasswordLinks;
import edsa.auth.RegistrationService;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriUtils;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Accounts and registration requests, for administrators only.
 *
 * <p>Professors register themselves; each registration waits here until an administrator
 * approves it — linking it to the imported faculty record it matches — or rejects it. An
 * administrator can still create an account by hand. An account is switched off rather than
 * deleted, so the duty history it is attached to still makes sense.
 *
 * <p>Approving, creating and resetting all hand the office a one-time password link to send to
 * the account's address; the page shows it once.
 *
 * <p>The sign-in list can be searched by name, address or faculty id. Every action here returns
 * to the search it was performed from, because the point of filtering to one person is to act on
 * them: throwing the filter away the moment somebody is disabled would mean retyping the name to
 * check it worked, and in a list of two hundred accounts that is where mistakes come from.
 */
@Controller
@PreAuthorize("hasRole('ADMIN')")
public class UserAdminController {

    private final AccountService accounts;
    private final RegistrationService registrations;
    private final PasswordLinks links;

    public UserAdminController(AccountService accounts, RegistrationService registrations, PasswordLinks links) {
        this.accounts = accounts;
        this.registrations = registrations;
        this.links = links;
    }

    @GetMapping("/users")
    public String page(@RequestParam(required = false) String search, Model model) {
        boolean searched = search != null && !search.isBlank();
        model.addAttribute("accounts", accounts.matching(search));
        model.addAttribute("accountTotal", accounts.all().size());
        model.addAttribute("unclaimed", registrations.unclaimedRecordsMatching(search));
        model.addAttribute("unclaimedTotal", registrations.unclaimedRecords().size());
        // Only the records nobody holds can be linked to, so the dropdown offers exactly those.
        model.addAttribute("linkable", registrations.unclaimedRecords());
        model.addAttribute("search", search);
        model.addAttribute("searched", searched);
        model.addAttribute("registrations", registrations.pending());
        model.addAttribute("linkExpiries", links.outstanding());
        model.addAttribute("now", LocalDateTime.now());
        return "users";
    }

    /**
     * Creates an account by hand, optionally for a named imported faculty record.
     *
     * <p>The faculty id comes from the "Not registered yet" list, where the administrator is
     * acting on a specific workbook row — so the link is made from the record rather than from
     * an address somebody typed, and the address can be anything. Creating and linking are two
     * statements rather than one transaction: if the link fails the account still exists,
     * unlinked and visible, with the Link control beside it, which is a state an administrator
     * can see and repair in one click rather than a silent half-failure.
     */
    @PostMapping("/users")
    public String create(@RequestParam String email,
                         @RequestParam String displayName,
                         @RequestParam(defaultValue = AppUser.PROFESSOR) String role,
                         @RequestParam(required = false) String facultyId,
                         @RequestParam(required = false) String search,
                         RedirectAttributes flash) {
        try {
            AppUser created = accounts.createAwaitingPassword(email, displayName, role);
            String linkedTo = "";
            if (facultyId != null && !facultyId.isBlank()) {
                try {
                    linkedTo = ", linked to faculty record "
                            + registrations.linkToRecord(created.id(), facultyId).facultyId();
                } catch (IllegalArgumentException notLinked) {
                    linkedTo = ", but it could not be linked to " + facultyId.trim().toUpperCase()
                            + " (" + notLinked.getMessage() + "). Link it from Manage.";
                }
            }
            showLink(flash, links.issue(created.id()));
            flash.addFlashAttribute("notice", "Created an account for " + created.email() + linkedTo
                    + ". It works once they set a password through the link below.");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return back(search);
    }

    @PostMapping("/users/registrations/{id}/approve")
    public String approve(@PathVariable long id, @RequestParam(defaultValue = AppUser.PROFESSOR) String role,
                          @RequestParam(required = false) String search,
                          RedirectAttributes flash) {
        try {
            PasswordLinks.Issued approved = registrations.approve(id, role);
            showLink(flash, approved);
            flash.addFlashAttribute("notice", "Approved " + approved.account().displayName()
                    + ", linked to faculty record " + approved.account().facultyId()
                    + ". They can sign in once they set a password through the link below.");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return back(search);
    }

    @PostMapping("/users/registrations/{id}/reject")
    public String reject(@PathVariable long id, @RequestParam(required = false) String search,
                         RedirectAttributes flash) {
        try {
            AppUser rejected = registrations.reject(id);
            flash.addFlashAttribute("notice", "Rejected the registration from " + rejected.email() + ".");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return back(search);
    }

    /** A new password link, for a forgotten password or one that may be known to somebody else. */
    @PostMapping("/users/{id}/password-link")
    public String newLink(@PathVariable long id, @RequestParam(required = false) String search,
                          RedirectAttributes flash) {
        try {
            PasswordLinks.Issued issued = links.issue(id);
            showLink(flash, issued);
            flash.addFlashAttribute("notice", "The old password for " + issued.account().email()
                    + " no longer works. Send them the link below.");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return back(search);
    }

    /** Shown once: the token is never stored, so a lost link means issuing a new one. */
    private static void showLink(RedirectAttributes flash, PasswordLinks.Issued issued) {
        String link = ServletUriComponentsBuilder.fromCurrentContextPath().path("/set-password")
                .queryParam("token", issued.token()).toUriString();
        String body = "Dear " + issued.account().displayName() + ",\n\nSet the password for your EDSA account ("
                + issued.account().email() + ") here. The link works once and expires on "
                + issued.expiresAt().toLocalDate() + " at " + issued.expiresAt().toLocalTime() + ".\n\n"
                + link + "\n\nExamination office";
        flash.addFlashAttribute("link", link);
        flash.addFlashAttribute("linkAccount", issued.account());
        flash.addFlashAttribute("linkExpires", issued.expiresAt().toLocalDate() + " " + issued.expiresAt().toLocalTime());
        // Encoded, so an address holding "?" or "&" cannot add recipients.
        flash.addFlashAttribute("mailto", "mailto:" + UriUtils.encode(issued.account().email(), StandardCharsets.UTF_8)
                + "?subject=" + UriUtils.encode("Your EDSA account", StandardCharsets.UTF_8)
                + "&body=" + UriUtils.encode(body, StandardCharsets.UTF_8));
    }

    @PostMapping("/users/active")
    public String setActive(@RequestParam String email, @RequestParam boolean active,
                            @RequestParam(required = false) String search, RedirectAttributes flash) {
        try {
            accounts.setActive(email, active);
            flash.addFlashAttribute("notice", (active ? "Enabled " : "Disabled ") + email);
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return back(search);
    }

    /**
     * Attaches an account to an imported faculty record by hand.
     *
     * <p>The repair for the one case the automatic email match cannot reach: a workbook row with
     * no address, or an address that is not the one the professor registered with. Without it an
     * account in that position never gets a faculty id, and so never gets a duty.
     */
    @PostMapping("/users/{id}/link")
    public String link(@PathVariable long id, @RequestParam String facultyId,
                       @RequestParam(required = false) String search, RedirectAttributes flash) {
        try {
            AppUser linked = registrations.linkToRecord(id, facultyId);
            flash.addFlashAttribute("notice", linked.displayName() + " now holds faculty record "
                    + linked.facultyId() + ", so duties and workload for that record are theirs.");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return back(search);
    }

    /** Frees a record attached to the wrong person, so the right one can take it. */
    @PostMapping("/users/{id}/unlink")
    public String unlink(@PathVariable long id, @RequestParam(required = false) String search,
                         RedirectAttributes flash) {
        try {
            AppUser unlinked = registrations.unlinkFromRecord(id);
            flash.addFlashAttribute("notice", unlinked.displayName()
                    + " is no longer linked to a faculty record, and has no duties until linked again.");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return back(search);
    }

    /**
     * Back to the list, still filtered to whatever was searched.
     *
     * <p>The term is encoded rather than pasted in: a name with an ampersand or a hash in it
     * would otherwise cut the query string short, or add a parameter nobody asked for.
     */
    private static String back(String search) {
        if (search == null || search.isBlank()) {
            return "redirect:/users";
        }
        return "redirect:/users?search=" + UriUtils.encodeQueryParam(search, StandardCharsets.UTF_8);
    }
}
