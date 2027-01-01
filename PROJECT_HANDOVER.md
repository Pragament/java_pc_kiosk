# Java PC Kiosk handover

## Deployment target

The Java client and teacher dashboard use the existing shared **intranet quiz**
Supabase project in **umesh1424's Org**. Its project reference is
`kvwjpzowmqhwlehrbxwx`. Use the local configuration described in [README](README.md).

## Migration review

Run [the read-only inventory](supabase/inspect-kiosk-deployment.sql) against the
shared database. SQL Editor execution may leave no CLI migration history.
Check deployed definitions and grants before applying or repeating any migration.

| Migration | Kiosk-specific changes |
| --- | --- |
| `20261127000300` | Change the `app_mode` default on `kiosk_private.class_sessions` to `ALLOWLIST` for future sessions. Create owner-scoped `public.kiosk_app_rules(uuid)` and grant authenticated execution. |
| `20261127000400` | Replace `public.record_usage_log(jsonb)` with a duration-aware definition. Preserve the signature and existing execution grants. |
| `20261127000500` | Create `kiosk_private.website_rules` with RLS and a unique constraint. Create authenticated RPCs `public.kiosk_set_website_rule(uuid,uuid,text,boolean)`, `public.kiosk_website_rules(uuid)`, and `public.kiosk_device_website_rules(uuid)`. |
| `20261230000200` | Add the optional columns `page_url` and `page_title` to `public.pc_activity_logs` and `public.usage_logs`. Create the internal `kiosk_private.page_url(jsonb)`. Replace `public.record_pc_activity(jsonb)` and `public.record_usage_log(jsonb)`, which now also store both values. Signatures, grants and RLS policies stay the same. |
| `20270101000000` | For the silent mode. Create `kiosk_private.pc_class_code(text)` and `public.kiosk_join_pc(text, boolean)`. A registered PC joins the open class that has this class code and is recorded as “PC” and its number. At most 8 wrong codes in 5 minutes. Nothing is recorded while the class is not started. |

The website setter increments the kiosk session policy version and upserts a
website rule when called by the class owner. Applying these files requires
explicit approval. The migrations require no project settings changes.

## Verification

Earlier live checks covered teacher sign-in, class creation, kiosk join,
heartbeat, activity storage, and a real Notepad launch. Local tests cover
migrations, access controls, cache synchronization, and offline replay.
After approval and deployment, repeat the live tests with synthetic records,
including managed Chrome and Edge block/unblock, foreground duration,
end-of-class recovery, and daily and historical reports.
