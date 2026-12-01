# Live monitoring and time estimates

The signed-in Android screen refreshes ticket and engineer snapshots every 15 seconds when no other request is running. A failed refresh marks the snapshot stale. This is polling, not background push or WebSockets.

The server calculates ticket age, assignment-to-acceptance time, current repair-cycle elapsed time and estimated remaining repair time from recorded timestamps. Remaining repair time excludes unmeasured queue delay, travel and pauses; it is not a promised resolution time. Overdue indicates elapsed active repair beyond the configured target. No downtime figure is inferred from tickets.

Admins can now configure skill categories and category repair targets in the app. Existing dispatch remains deterministic and requires a configured target, matching engineer skill, fresh availability and no other active ticket.

CI now explicitly provisions Android SDK command-line tools before installing platform 35. Build success must be verified from actual Actions results.
