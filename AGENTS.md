#### DO NOT

- Don't over-engineer; complex optimizations for stateless functions can be accepted
- Don't create complex patches for low value edge cases
- Don't add verbose comments; only add comments for complex logic or confusing calls
- Don't duplicate unit tests; check existing tests before adding new tests
- Don't use vague or partial assertion in tests; avoid `contains` whenever possible
- Don't extract `Assert` in tests; extract `Arrange` and even `Act` if you have to
- Don't add low value tests; avoid tests that are unlikely to fail
- Don't patch QuickJS; use the original, public QuickJS API

#### DO

- Make your functions clean, concise and focused; including naming and logic (e.g., prefer `release_js_function_by_handles(handles)` over `release_js_function_pairs(first_handle)`)
- Prefer clean and fresh APIs over compatibility patches when introducing breaking changes
- Fail a case before fixing it
- Prefer single-line, concise, and accurate commit messages
- Simplify and improve your design and implementation until you can't

#### REVIEW

- Reject complex, unreadable patches for cases that are unlikely to occur in practice

#### CONTRIBUTING

Please read [CONTRIBUTING.md](CONTRIBUTING.md)
