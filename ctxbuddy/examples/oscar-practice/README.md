# oscar-practice

Tests [SafeBuddy](../../docs/SAFEBUDDY.md) on a real shop, [django-oscar](https://github.com/django-oscar/django-oscar).

**The holes are ours.** `patches.mjs` plants them in a local copy; django-oscar checks all of this correctly. The copy has no remote, so it cannot be pushed to django-oscar by mistake.

You need a clone of django-oscar and a Python with its sandbox requirements installed. Then: `node examples/oscar-practice/score.mjs <clone> <its Python>`

If SafeBuddy ever proves a hole in the version without our patches, do not publish it. Check it, then tell the project's makers in private.
