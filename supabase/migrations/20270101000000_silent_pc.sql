-- Silent mode: a registered PC joins one fixed class by itself, without a student. The records carry the number
-- of the PC. The class must still be started by its teacher, and ends with it. Apply after 20261231000200.
begin;

-- A PC in silent mode has no student. One test database had made this column mandatory.
do $$
begin
    if exists (select 1 from pg_attribute where attrelid = 'kiosk_private.student_sessions'::regclass
               and attname = 'ledger_student_id' and attnotnull) then
        alter table kiosk_private.student_sessions alter column ledger_student_id drop not null;
    end if;
end;
$$;

-- The code an administrator types at the setup: the first 8 characters of the class's own long id.
create function kiosk_private.pc_class_code(p_class text)
returns text language sql immutable set search_path = ''
as $$ select upper(left(replace(p_class, '-', ''), 8)) $$;

-- With p_join false it only checks the code, for the setup.
create function public.kiosk_join_pc(p_class text, p_join boolean default true)
returns jsonb language plpgsql security definer set search_path = ''
as $$
declare
    device kiosk_private.kiosks%rowtype;
    wanted text := upper(regexp_replace(coalesce(p_class, ''), '[\s-]', '', 'g'));
    found_classes text[];
    chosen text;
    title text;
    open_session uuid;
    label text;
    result uuid;
begin
    select * into device from kiosk_private.kiosks where user_id = kiosk_private.current_device() for update;
    if not found then raise exception 'Registered PC required' using errcode = '42501'; end if;
    update kiosk_private.kiosks set last_seen = statement_timestamp() where user_id = device.user_id;
    label := 'PC ' || device.pc_name;
    if exists (select 1 from kiosk_private.join_attempts where device_id = device.user_id and attempts >= 8
               and window_start > statement_timestamp() - interval '5 minutes') then
        return jsonb_build_object('error', 'Too many wrong codes. Try again in 5 minutes.');
    end if;

    select array_agg(class_code) into found_classes from public.kiosk_classes
    where owner_id is not null and length(wanted) = 8 and kiosk_private.pc_class_code(class_code) = wanted;
    if coalesce(cardinality(found_classes), 0) <> 1 then
        insert into kiosk_private.join_attempts as existing values (device.user_id, statement_timestamp(), 1)
        on conflict (device_id) do update
        set attempts = case when existing.window_start <= statement_timestamp() - interval '5 minutes'
                            then 1 else existing.attempts + 1 end,
            window_start = case when existing.window_start <= statement_timestamp() - interval '5 minutes'
                                then statement_timestamp() else existing.window_start end;
        return jsonb_build_object('error', 'There is no class with this code.');
    end if;
    chosen := found_classes[1];
    select class_name into title from public.kiosk_classes where class_code = chosen;

    select id into open_session from kiosk_private.class_sessions
    where class_code = chosen and ended_at is null and expires_at > statement_timestamp() for share;
    if open_session is null or not coalesce(p_join, true) then
        return jsonb_build_object('waiting', open_session is null, 'class_name', title);
    end if;

    update kiosk_private.kiosks set class_codes = array_append(class_codes, chosen)
    where user_id = device.user_id and not chosen = any(class_codes);
    -- After a restart the PC goes on in the place it had.
    select id into result from kiosk_private.student_sessions
    where device_id = device.user_id and left_at is null and session_id = open_session and roll_number = label;
    if result is null then
        update kiosk_private.student_sessions set left_at = statement_timestamp()
        where device_id = device.user_id and left_at is null;
        insert into kiosk_private.student_sessions (session_id, device_id, student_name, roll_number)
        values (open_session, device.user_id, label, label) returning id into result;
    end if;
    return jsonb_build_object('student_session', result, 'class_code', chosen, 'class_name', title,
        'name', label, 'admission_number', label);
end;
$$;

revoke all on function kiosk_private.pc_class_code(text), public.kiosk_join_pc(text,boolean)
    from public, anon, authenticated;
grant execute on function public.kiosk_join_pc(text,boolean) to anon, authenticated;

notify pgrst, 'reload schema';
commit;
