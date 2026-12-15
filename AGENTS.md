# Commit Guidelines

Commit messages are part of the project's documentation. Write them for
another developer who may need to understand the change months or years
later without having been involved in the original discussion.

## General Rules

1. Separate the subject from the body with a blank line.
2. Limit the entire header, including type and scope, to 70 characters.
3. Keep the type lowercase and capitalize the first word of the subject.
4. Do not end the subject line with a period.
5. Use the imperative mood in the subject line.
6. Use the body to explain what changed and why.
7. Wrap body and footer prose at 72 characters, with a hard maximum of
   100 characters per line.
8. Each commit should represent a single, coherent, stable change.

## Commit Message Format

```
<type>[(<scope>)]: <subject>

<body>

<footer>
```

The header is required. The scope, body, and footer are optional. Include
a body whenever the change warrants further explanation.

Use a scope when it names an established component of the project.
Omit it when no meaningful scope applies. Square brackets and angle
brackets in the template are placeholders, not literal message text.

### Type

| Type | Use for |
| --- | --- |
| `build` | Gradle, build system, or external dependency changes |
| `ci` | CI configuration files and scripts |
| `docs` | Documentation-only changes |
| `feat` | A new feature |
| `fix` | A bug fix |
| `perf` | Performance improvements |
| `refactor` | Code changes that neither fix a bug nor add a feature |
| `style` | Formatting changes that do not affect code behaviour |
| `test` | Adding or correcting tests |
| `meta` | Repository tooling, such as hooks or editor configuration |
| `license` | License changes |
| `revert` | Reverting a previous commit |

### Subject

Summarize the change in the imperative, present tense. A useful check
is whether the subject, without its type and scope, completes the
sentence "If applied, this commit will ...".

Choose a specific, concise subject that communicates the purpose of
the change. Use the terminology already established in the codebase.

### Body

Use the body to communicate the reasoning behind the change.

Explain how things worked before, what was wrong with that behaviour,
and why the chosen change addresses the problem. Include the context
needed to understand the change independently of the original
conversation or task.

Technical details are welcome when they clarify the cause of a bug,
an important design decision, an assumption, a trade-off, or a
non-obvious consequence. Name relevant classes, methods, variables,
and Android lifecycle events when doing so makes the explanation more
precise. Assume the reader is a developer familiar with the codebase.

Do not simply translate the diff into English. The code shows the
implementation; the commit message should explain the reasoning
behind it. Avoid repeating the subject or stating the obvious.

Write naturally, as one engineer explaining a change to another.
Use paragraphs or lists as appropriate. Do not enforce a fixed number
of paragraphs, a fixed sequence of ideas, or a mandatory problem,
solution, and testing template. The imperative mood is required only
in the subject.

Discuss tests when they establish an important behavioural guarantee
or cover a non-obvious case. Mention verification results and material
verification gaps when relevant. Avoid routine test summaries that
provide no additional context.

Omit the body if the subject conveys everything a future maintainer
needs to know.

### Footer

Include known Jira or GitHub issue references in the footer. Use
`Fixes` or `Closes` only when the commit resolves the issue; otherwise,
use `Refs`.

For Sentry issues, use `Sentry: <issue URL>`.

Describe breaking changes in a footer beginning with
`BREAKING CHANGE: `, followed by their impact and any migration steps.

Wrap continuation lines using the same limits as the body. Omit
unknown references and omit the footer when there are no references
or breaking changes.

### Revert

Prefix the original commit header with `revert: `. Include the
following in the body, using the full SHA of the reverted commit:

```
This reverts commit <hash>.
```

Explain the reason for the revert when it is not otherwise clear.

## Examples

### Bug fix

```
fix(player): Restore lifecycle handling after fullscreen failure

Lifecycle callbacks are ignored while a fullscreen transition is in
progress. If the transition throws an exception, isInTransition is
never reset and subsequent lifecycle events continue to be ignored.

Restoring the flag in finally allows lifecycle handling to resume
even when a transition fails. The previous value is used rather than
false so that an outer transition, if any, remains protected.
```

### Simple change

```
docs: Correct the player initialization example
```

## Instructions for AI-generated Commit Messages

- Read the staged diff and relevant code before drafting the message.
  Use the user's context, related issue, and existing code where
  available to understand why the change was made.
- Describe the resulting change and the engineering reasoning, not
  the chronological steps taken to produce it.
- Prefer concrete explanations to vague claims about improving
  robustness, reliability, maintainability, or consistency.
- Do not force every message to follow the same prose structure.
- Do not hide useful technical detail merely to make a message shorter.
- Do not invent motivations, observed behaviour, issue references,
  test results, or verification claims. Distinguish inferred
  consequences from observed failures where necessary.
- Include verification claims only when supported by evidence.
  Mention material verification gaps; never imply that unrun tests
  passed.
- Check the allowed type, capitalization, imperative subject, line
  lengths, and blank lines before returning the message.
- When asked only for a commit message, return the message without
  commentary or Markdown fences.

## References

- https://chris.beams.io/git-commit
- https://conventionalcommits.org/
- https://github.com/angular/angular/blob/master/CONTRIBUTING.md
