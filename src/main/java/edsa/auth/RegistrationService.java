package edsa.auth;

import edsa.core.Post;
import edsa.data.ExamDataRepository;
import edsa.data.FacultyContact;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Professors register themselves; an administrator approves or rejects each registration.
 *
 * <p>Approval does not depend on the workbook: the administrator may approve anybody. An account
 * is linked to an imported faculty record — so duties, workloads and leave are theirs — only when
 * the record carries the same email address, at approval or whenever a later import lists it
 * ({@link #linkImportedRecords}). A claimed faculty id alone never links an account, so somebody
 * typing a colleague's id gets none of the colleague's duties. Nothing is created from the
 * workbook: a name in it never becomes an account by itself. A pending or rejected registration
 * cannot sign in.
 *
 * <p>Nothing here proves the registrant owns the address they typed, so approval does not let
 * them in: the account is only usable once its owner sets the password through the one-time link
 * the office sends to that address ({@link PasswordLinks}). Somebody registering with a
 * colleague's email gets nothing.
 */
@Service
public class RegistrationService {

    /** A pending registration with the imported record it matches, and anything that disagrees. */
    public record Request(AppUser account, FacultyContact record, List<String> mismatches) {

        public boolean hasRecord() {
            return record != null;
        }

        /** Approval links the account to this record only when it carries the same email address. */
        public boolean willLink() {
            return record != null && record.hasEmail() && record.email().equalsIgnoreCase(account.email());
        }

        /** Senior for an imported Professor, junior otherwise. The administrator may change it. */
        public String suggestedRole() {
            Post post = record == null ? null : Post.of(record.post());
            return post != null && post.isSenior() ? AppUser.SENIOR : AppUser.PROFESSOR;
        }
    }

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final ExamDataRepository records;
    private final PasswordLinks links;

    public RegistrationService(UserRepository users, PasswordEncoder encoder, ExamDataRepository records,
                               PasswordLinks links) {
        this.users = users;
        this.encoder = encoder;
        this.records = records;
        this.links = links;
    }

    /**
     * Records a registration as pending. The password is hashed here and never stored as typed.
     *
     * @throws IllegalArgumentException with a message for the form when anything is wrong, or
     *                                  when the address or the faculty id is already taken
     */
    @Transactional
    public void register(String name, String email, String facultyId, String department,
                         String password, String confirmPassword) {
        String cleanName = required(name, "your full name", 120);
        String cleanId = required(facultyId, "your faculty id", 40).toUpperCase();
        String cleanDepartment = department == null || department.isBlank() ? null : department.trim();
        if (cleanDepartment != null && cleanDepartment.length() > 60) {
            throw new IllegalArgumentException("The department is longer than 60 characters");
        }
        if (!AccountService.isWellFormed(email)) {
            throw new IllegalArgumentException("Enter a valid institutional email address");
        }
        if (password == null || password.length() < 8) {
            throw new IllegalArgumentException("The password must be at least 8 characters");
        }
        if (!password.equals(confirmPassword)) {
            throw new IllegalArgumentException("The two passwords do not match");
        }

        Optional<AppUser> existing = users.findByEmail(email);
        if (existing.isPresent() && !AppUser.REJECTED.equals(existing.get().status())) {
            throw new IllegalArgumentException(AppUser.PENDING.equals(existing.get().status())
                    ? "A registration for that address is already waiting for approval"
                    : "An account already exists for that address");
        }
        if (users.findByFacultyId(cleanId).isPresent()) {
            throw new IllegalArgumentException("Faculty id " + cleanId + " already has an account");
        }
        Optional<AppUser> otherClaim = users.pendingClaimOf(cleanId);
        if (otherClaim.isPresent() && !otherClaim.get().email().equalsIgnoreCase(email.trim())) {
            throw new IllegalArgumentException("A registration for faculty id " + cleanId
                    + " is already waiting for approval");
        }

        String hash = encoder.encode(password);
        try {
            if (existing.isPresent()) {
                users.reopenRegistration(existing.get().id(), hash, cleanName, cleanId, cleanDepartment);
            } else {
                users.createRegistration(email, hash, cleanName, cleanId, cleanDepartment);
            }
        } catch (DuplicateKeyException race) {
            throw new IllegalArgumentException("An account already exists for that address");
        }
    }

    /** Every registration waiting for a decision, oldest first, matched against the imported records. */
    public List<Request> pending() {
        List<FacultyContact> onRecord = records.facultyContacts();
        return users.withStatus(AppUser.PENDING).stream().map(account -> describe(account, onRecord)).toList();
    }

    /**
     * Approves a registration, whether or not the workbook lists them: gives it a role, links it
     * to the imported record with the same email when there is one nobody else holds, and issues
     * the password link the office sends to the registered address. Until that link is used
     * nobody can sign in, not even with the password typed when registering.
     *
     * @param role {@link AppUser#SENIOR} or {@link AppUser#PROFESSOR}; anything else means junior
     * @throws IllegalArgumentException when it is unknown or no longer pending
     */
    @Transactional
    public PasswordLinks.Issued approve(long id, String role) {
        AppUser account = users.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("There is no registration numbered " + id));
        if (!AppUser.PENDING.equals(account.status())) {
            throw new IllegalArgumentException("That registration has already been decided");
        }
        Request request = describe(account, records.facultyContacts());
        String facultyId = request.willLink() && users.findByFacultyId(request.record().id()).isEmpty()
                ? request.record().id() : null;
        String granted = AppUser.SENIOR.equals(role) ? AppUser.SENIOR : AppUser.PROFESSOR;
        try {
            if (!users.approve(id, facultyId, granted)) {
                throw new IllegalArgumentException("That registration has already been decided");
            }
        } catch (DuplicateKeyException race) {
            throw new IllegalArgumentException("Faculty record " + facultyId + " already has an account");
        }
        return links.issue(id);
    }

    /**
     * Links approved accounts that have no faculty record to the imported record carrying the same
     * email, when nobody else holds it. Run after a workbook import, so somebody approved before
     * the workbook listed them gets their duties once it does.
     *
     * @return how many accounts were linked
     */
    @Transactional
    public int linkImportedRecords() {
        List<FacultyContact> onRecord = records.facultyContacts();
        int linked = 0;
        for (AppUser account : users.withStatus(AppUser.APPROVED)) {
            if (account.isLinkedToFaculty()) {
                continue;
            }
            Optional<FacultyContact> record = onRecord.stream()
                    .filter(contact -> contact.hasEmail() && contact.email().equalsIgnoreCase(account.email()))
                    .findFirst();
            if (record.isPresent() && users.findByFacultyId(record.get().id()).isEmpty()
                    && users.linkFaculty(account.id(), record.get().id())) {
                linked++;
            }
        }
        return linked;
    }

    /**
     * Attaches an approved account to an imported faculty record, chosen by an administrator.
     *
     * <p>The way out of the one case the automatic match cannot handle: the workbook's Email
     * column is blank, or the address on it is not the one the professor registered with. Such
     * an account is approved and can sign in, but holds no faculty id, so it gets no duties, no
     * workload and no points — and nothing else in the application can ever repair that, because
     * every automatic link goes through the email.
     *
     * <p>A person decides it, and that is the point rather than a shortcut. Trusting the faculty
     * id somebody typed when registering would let anyone claim a colleague's record and inherit
     * their duties; an administrator comparing the registration against the imported row is the
     * check that replaces the email match, not a way around it.
     *
     * @throws IllegalArgumentException when the account or the record is unknown, the account is
     *                                  not approved, it already holds a record, or another
     *                                  account holds the one asked for
     */
    @Transactional
    public AppUser linkToRecord(long accountId, String facultyId) {
        AppUser account = users.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("There is no account numbered " + accountId));
        if (!account.isApproved()) {
            throw new IllegalArgumentException("Approve the registration first");
        }
        if (account.isLinkedToFaculty()) {
            throw new IllegalArgumentException(account.displayName() + " is already linked to "
                    + account.facultyId() + ". Unlink that first.");
        }
        String wanted = facultyId == null ? "" : facultyId.trim().toUpperCase();
        FacultyContact record = records.facultyContacts().stream()
                .filter(contact -> contact.id().equalsIgnoreCase(wanted))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No imported faculty record has id " + wanted));
        users.findByFacultyId(record.id()).ifPresent(holder -> {
            throw new IllegalArgumentException("Faculty record " + record.id() + " already belongs to "
                    + holder.displayName());
        });
        try {
            if (!users.linkFaculty(accountId, record.id())) {
                throw new IllegalArgumentException("That account already holds a faculty record");
            }
        } catch (DuplicateKeyException race) {
            throw new IllegalArgumentException("Faculty record " + record.id() + " already has an account");
        }
        return users.findById(accountId).orElseThrow();
    }

    /** Frees a record attached to the wrong person, so the right one can take it. */
    @Transactional
    public AppUser unlinkFromRecord(long accountId) {
        AppUser account = users.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("There is no account numbered " + accountId));
        if (!users.unlinkFaculty(accountId)) {
            throw new IllegalArgumentException(account.displayName() + " is not linked to a faculty record");
        }
        return account;
    }

    /**
     * Imported faculty records that no account holds, newest import first in id order.
     *
     * <p>The answer to "who has not registered yet?", which the office otherwise has to work out
     * by reading two lists side by side. A record appears here whether nobody has registered for
     * it or whether somebody has registered and could not be matched to it.
     */
    public List<FacultyContact> unclaimedRecords() {
        return records.facultyContacts().stream()
                .filter(contact -> users.findByFacultyId(contact.id()).isEmpty())
                .toList();
    }

    /** Those of them matching a search by id, name, address or department. */
    public List<FacultyContact> unclaimedRecordsMatching(String search) {
        String needle = search == null ? "" : search.trim().toLowerCase();
        if (needle.isEmpty()) {
            return unclaimedRecords();
        }
        return unclaimedRecords().stream().filter(contact -> has(contact.id(), needle)
                || has(contact.name(), needle)
                || has(contact.email(), needle)
                || has(contact.department(), needle)).toList();
    }

    private static boolean has(String field, String lowercaseNeedle) {
        return field != null && field.toLowerCase().contains(lowercaseNeedle);
    }

    /** @throws IllegalArgumentException when it is unknown or no longer pending */
    @Transactional
    public AppUser reject(long id) {
        AppUser account = users.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("There is no registration numbered " + id));
        if (!users.reject(id)) {
            throw new IllegalArgumentException("That registration has already been decided");
        }
        return account;
    }

    /** The imported record a registration matches: by its claimed id, else by its email. */
    static Request describe(AppUser account, List<FacultyContact> onRecord) {
        String claimed = account.claimedFacultyId() == null ? "" : account.claimedFacultyId();
        FacultyContact record = onRecord.stream().filter(contact -> contact.id().equalsIgnoreCase(claimed))
                .findFirst()
                .or(() -> onRecord.stream()
                        .filter(contact -> contact.hasEmail() && contact.email().equalsIgnoreCase(account.email()))
                        .findFirst())
                .orElse(null);
        List<String> mismatches = new ArrayList<>();
        if (record == null) {
            mismatches.add("Not in the imported faculty records: no duties until a workbook lists this email");
            return new Request(account, null, mismatches);
        }
        if (!record.id().equalsIgnoreCase(claimed)) {
            mismatches.add("Claimed id " + claimed + ", but the record with this email is " + record.id());
        }
        if (!normalised(record.name()).equals(normalised(account.displayName()))) {
            mismatches.add("Name on record: " + record.name());
        }
        if (!record.hasEmail()) {
            mismatches.add("The record has no email address, so approving will not link them to it");
        } else if (!record.email().equalsIgnoreCase(account.email())) {
            mismatches.add("Email on record: " + record.email() + ". Approving will not link them to "
                    + record.id());
        }
        if (account.claimedDepartment() != null && record.department() != null
                && !record.department().equalsIgnoreCase(account.claimedDepartment())) {
            mismatches.add("Department on record: " + record.department());
        }
        return new Request(account, record, mismatches);
    }

    private static String normalised(String name) {
        return name == null ? "" : name.replaceFirst("(?i)^(dr|prof)\\.?\\s+", "").trim().toLowerCase();
    }

    private static String required(String value, String what, int max) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Enter " + what);
        }
        if (value.trim().length() > max) {
            throw new IllegalArgumentException(Character.toUpperCase(what.charAt(0)) + what.substring(1)
                    + " is longer than " + max + " characters");
        }
        return value.trim();
    }
}
