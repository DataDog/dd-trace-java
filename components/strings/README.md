# strings

String-specific algorithms over text and text ranges: `StringIndex` (an immutable string set),
`StringCanonicalizer` (per-parse string sharing) and `SubSequence` (an allocation-free substring
view).

**What belongs here:** algorithms whose subject is text itself. **What doesn't:** tracer-domain
helpers that happen to take strings, such as tag, header or resource-name handling. Those stay with
the code that owns that domain.

Depends only on `components:collections` (for hashing).
