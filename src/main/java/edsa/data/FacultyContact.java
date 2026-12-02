package edsa.data;

/**
 * An imported faculty member as the Accounts page needs them: who they are, where to reach
 * them, and their post (which suggests the role a registration is approved with).
 *
 * <p>Deliberately not {@code edsa.core.Faculty}. The core plans examinations and has no use
 * for a contact address; this record exists so an account can be tied to the faculty id that
 * came out of the workbook.
 */
public record FacultyContact(String id, String name, String email, String department, String post) {

    public boolean hasEmail() {
        return email != null && !email.isBlank();
    }

    /**
     * The account role this post suggests, as the name of one.
     *
     * <p>A post is a job title from the workbook ("Professor", "Assistant Professor"); a role is
     * what an account may do. The two are different vocabularies and the mapping is a suggestion
     * an administrator can override, which is why this returns the suggestion rather than
     * deciding anything.
     *
     * <p>Returned as a plain string, not a constant from {@code edsa.auth}: files are read below
     * accounts in the package order, and importing upward to borrow a name would be the first
     * step in letting the importer know what a role is.
     */
    public String suggestedRole() {
        edsa.core.Post known = edsa.core.Post.of(post);
        return known != null && known.isSenior() ? "SENIOR" : "PROFESSOR";
    }
}
