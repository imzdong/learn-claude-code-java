---
name: code-review
description: Review Java source files for correctness, safety, and readability
---

# Code Review

When this skill is loaded, follow these steps:

1. Read each target Java file with `read_file`.
2. Check for:
   - Null handling and exception swallowing
   - Command injection or path traversal in tool implementations
   - Resource leaks (unclosed streams, temp files)
   - Thread safety and timeout handling
3. Report findings as a short list with file name and line number.
4. Do not edit files unless the user explicitly asks.
