# Rust documentation fallback

## Repository precedence

Use the repository's own format, tooling, generators, and coherent conventions
first. When coherent repository conventions conflict with this adapter, the
repository wins. Preserve the local rustdoc convention and lint configuration.
Treat this adapter as a fallback, not a house style.

## Public surface

Document only intended public declarations. Cover parameters, return values,
types, lifetimes, ownership, and invariants that callers can see without
narrating the signature.

## Native format

Use rustdoc in native placement and native syntax. `///`, `//!`, `/**`, and
`/*!` become documentation attributes. When an item is passed to declarative
or procedural macros, those attributes are macro input and can affect
generated code. Doctests compile or run. Preserve item versus module placement
and test behavior.

## Errors and lifecycle

Document panics, errors, safety requirements, ownership lifecycle, feature
gates, platform behavior, and rustdoc links to items by name when users must
account for them. Keep claims conditional where `cfg` or features alter
behavior.

## Examples

Prefer repository examples and the local convention for hidden setup. Verify
examples through rustdoc doctests and show only the code readers need.

## Links and cross references

Use rustdoc links to items by name and repository cross references. Resolve
every target under the relevant features and avoid guessed item paths.

## Generated documentation

Establish generated ownership before editing rustdoc output. Change
authoritative source inputs, run the repository's regeneration workflow, and
inspect output that depends on features.

## Protected directives and semantic comments

Protected directives and semantic comments are not ordinary documentation
edits. Preserve attributes other than doc attributes, lint controls, feature
gates, and macro input. Treat doc comments and explicit `#[doc = "..."]`
identically on macro input. Edit them only when repository convention
classifies both forms as documentation and compile, expansion, and generated
output checks that account for macros establish no effect on generated code or
at runtime. Otherwise both forms are protected. Ordinary Rust doc comments
remain editable when the item is not macro input and proof that the change is
limited to documentation is established.

## Fixture cases

- **Allowed:** Clarify an ordinary public function's doc comment when the item
  is not macro input and proof that the change is limited to documentation
  exists.
- **Disallowed:** Rewrite a lint attribute or a doc attribute that a macro can
  see without generated code checks that account for macros.
- **Conditional:** Change doc comments and explicit `#[doc = "..."]` on macro
  input only when repository convention classifies both as documentation and
  compile, expansion, and generated output checks that account for macros
  establish no effect on generated code or at runtime.

## Verification limited to documentation

Run configured lints, `cargo doc --no-deps`, `cargo test --doc`, and focused
tests under relevant features. For macro input, run configured compile or
expansion checks that account for macros and inspect generated output for code
or runtime changes. Inspect generated links and warnings. If the repository
lacks a mechanical proof of token, AST, or trivia equivalence, report the
boundary as `not mechanically proven` even if checks pass.
