# Changes to the brain

One `.patch` file per change, applied in name order by `brain/setup.sh` on top of the commit in
`brain/UPSTREAM`. Made with `git format-patch` in a checkout of that commit, so each file says
what it does and why in its own message. `docs/13-brain-bridge.md` has the list.

To change one: check out the commit in `brain/UPSTREAM`, apply the patches in order with `git am`,
change the commit, run that project's own tests (`python -m pytest tests`), and write the file
again with `git format-patch -1 --stdout --no-signature <commit>`. Then run `brain/setup.sh` here.
