begin;

-- The teacher chooses in the new class form whether listed apps start allowed or blocked.
-- BLOCKLIST: all apps are allowed until the teacher blocks one. Classes from before get this too.
alter table public.kiosk_classes add column app_mode text not null default 'BLOCKLIST'
    check (app_mode in ('BLOCKLIST', 'ALLOWLIST'));
alter table kiosk_private.class_sessions alter column app_mode set default 'BLOCKLIST';

-- One function with a default, so a dashboard that sends only the name and subject keeps working.
drop function public.kiosk_create_class(text, text);
create function public.kiosk_create_class(p_name text, p_subject text, p_app_mode text default 'BLOCKLIST')
returns text language plpgsql security definer set search_path = ''
as $$
declare code text := gen_random_uuid()::text;
begin
    if not exists (select 1 from public.teacher_profiles where user_id = auth.uid()) then
        raise exception 'Teacher profile required' using errcode = '42501';
    end if;
    if nullif(btrim(p_name), '') is null then
        raise exception 'Class name required' using errcode = '22023';
    end if;
    insert into public.kiosk_classes (class_code, owner_id, class_name, subject, app_mode)
    values (code, auth.uid(), btrim(p_name), btrim(p_subject), coalesce(p_app_mode, 'BLOCKLIST'));
    insert into public.teacher_class_assignments values (auth.uid(), code);
    return code;
end;
$$;

-- As before, but a new session starts with the setting of its class.
create or replace function public.kiosk_start_class(p_class text)
returns uuid language plpgsql security definer set search_path = ''
as $$
declare
    result uuid;
    mode text;
begin
    select app_mode into mode from public.kiosk_classes
    where class_code = p_class and owner_id = auth.uid() for update;
    if not found then raise exception 'Class owner required' using errcode = '42501'; end if;
    update kiosk_private.class_sessions set ended_at = expires_at
    where class_code = p_class and ended_at is null and expires_at <= statement_timestamp();
    select id into result from kiosk_private.class_sessions where class_code = p_class and ended_at is null;
    if result is null then
        insert into kiosk_private.class_sessions (class_code, app_mode) values (p_class, mode) returning id into result;
    end if;
    return result;
end;
$$;

revoke all on function public.kiosk_create_class(text, text, text) from public, anon, authenticated;
grant execute on function public.kiosk_create_class(text, text, text) to authenticated;

commit;

notify pgrst, 'reload schema';
