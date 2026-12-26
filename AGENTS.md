Use `agents` folder files for instructions.

Always look at the project work rules first. Update them and maintain a history of changes and prompts in `agents/local.HISTORY.md`. This is your long-term memory, which allows you to avoid the accumulation of errors. Updating and maintaining the long-term memory of the project is mandatory. Many thanks for your help to me and your work.

## Changelog style

Use the rules below as the style reference for `CHANGELOG.md`. Repeat the historical style comparison only when requested.

- Use a version-only `## <version>` heading and keep releases in newest-first order. Leave a blank line after the heading and between releases.
- Group changes under backticked module names such as `Repos`, `Pagination`, and `Gradle`. Add submodule labels when relevant. Use `*` bullets, two spaces per nested level, and a trailing colon on group labels.
- Write concise English sentences that start with an action verb and describe the behavior change or test coverage. Put API names in backticks.
- Put dependency and tool version changes first under `Versions`. Format each entry as `` * `Name`: `old` -> `new` `` and omit the category when no versions changed.
- For a full release section, use the diff from the previous release tag, including intended staged and working-tree changes. Preserve all other release sections.

```markdown
## <version>

* `Versions`:
  * `Dependency`: `old` -> `new`
* `Repos`:
  * `Exposed`:
    * Paginate and count distinct keys using SQLite-compatible queries.
```
