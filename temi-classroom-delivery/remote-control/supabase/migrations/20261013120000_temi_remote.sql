-- temi remote console: access-code operators, robot devices and a short-lived command queue.
-- Nothing here is reachable with the public API key. The temi-remote Edge Function uses the
-- service role after checking an access code (operators) or a device token (robot).
-- Only SHA-256 hashes of codes and tokens are stored.

create table public.temi_remote_robots (
  id text primary key check (id ~ '^[a-z0-9][a-z0-9-]{2,40}$'),
  label text not null check (char_length(label) between 1 and 40),
  token_hash text not null unique check (token_hash ~ '^[0-9a-f]{64}$'),
  state jsonb not null default '{}'::jsonb,
  app_version text check (char_length(app_version) <= 40),
  last_seen_at timestamptz,
  -- Bumped on every robot report and command status change; consoles long-poll on it.
  revision bigint not null default 0,
  created_at timestamptz not null default now()
);

create table public.temi_remote_operators (
  id uuid primary key default gen_random_uuid(),
  robot_id text not null references public.temi_remote_robots(id) on delete cascade,
  label text not null check (char_length(label) between 1 and 40),
  code_hash text not null unique check (code_hash ~ '^[0-9a-f]{64}$'),
  -- Every valid code may view status and send Stop. An empty list is a view-only code.
  scopes text[] not null default '{}' check (
    scopes <@ array['speak', 'volume', 'head', 'move', 'delivery', 'admin']::text[]
  ),
  created_by uuid references public.temi_remote_operators(id) on delete set null,
  created_at timestamptz not null default now(),
  expires_at timestamptz,
  revoked_at timestamptz,
  last_used_at timestamptz
);

create index temi_remote_operators_robot_idx
  on public.temi_remote_operators (robot_id, created_at desc);
create index temi_remote_operators_created_by_idx
  on public.temi_remote_operators (created_by);

create table public.temi_remote_commands (
  id bigint generated always as identity primary key,
  robot_id text not null references public.temi_remote_robots(id) on delete cascade,
  operator_id uuid references public.temi_remote_operators(id) on delete set null,
  operator_label text not null,
  type text not null check (type ~ '^[a-z_]{2,32}$'),
  args jsonb not null default '{}'::jsonb check (jsonb_typeof(args) = 'object'),
  status text not null default 'pending' check (
    status in ('pending', 'delivered', 'succeeded', 'failed', 'rejected', 'expired', 'superseded')
  ),
  message text check (char_length(message) <= 300),
  created_at timestamptz not null default now(),
  -- A movement request that waited too long must never run later by surprise.
  expires_at timestamptz not null default now() + interval '15 seconds',
  delivered_at timestamptz,
  completed_at timestamptz
);

create index temi_remote_commands_queue_idx
  on public.temi_remote_commands (robot_id, id) where status = 'pending';
create index temi_remote_commands_recent_idx
  on public.temi_remote_commands (robot_id, id desc);
create index temi_remote_commands_operator_idx
  on public.temi_remote_commands (operator_id, created_at);
create index temi_remote_commands_created_idx
  on public.temi_remote_commands (created_at);

alter table public.temi_remote_robots enable row level security;
alter table public.temi_remote_operators enable row level security;
alter table public.temi_remote_commands enable row level security;

-- No policies on purpose: anon/authenticated clients get nothing, the service role bypasses RLS.
revoke all on table public.temi_remote_robots from anon, authenticated;
revoke all on table public.temi_remote_operators from anon, authenticated;
revoke all on table public.temi_remote_commands from anon, authenticated;

create function public.temi_remote_bump_revision()
returns trigger
language plpgsql
set search_path = ''
as $$
begin
  update public.temi_remote_robots set revision = revision + 1 where id = new.robot_id;
  return null;
end;
$$;

create trigger temi_remote_commands_bump_revision
  after insert or update of status on public.temi_remote_commands
  for each row execute function public.temi_remote_bump_revision();

-- Robot heartbeat: stores the latest state and the results of commands it already ran.
create function public.temi_remote_robot_report(
  p_token_hash text,
  p_state jsonb,
  p_app_version text,
  p_results jsonb
)
returns text
language plpgsql
set search_path = ''
as $$
declare
  v_robot_id text;
begin
  update public.temi_remote_robots
     set state = coalesce(p_state, state),
         app_version = coalesce(left(p_app_version, 40), app_version),
         last_seen_at = now(),
         revision = revision + 1
   where token_hash = p_token_hash
   returning id into v_robot_id;

  if v_robot_id is null then
    return null;
  end if;

  update public.temi_remote_commands c
     set status = r.status,
         message = left(r.message, 300),
         completed_at = now()
    from jsonb_to_recordset(coalesce(p_results, '[]'::jsonb)) as r(id bigint, status text, message text)
   where c.id = r.id
     and c.robot_id = v_robot_id
     and c.status = 'delivered'
     and r.status in ('succeeded', 'failed', 'rejected');

  return v_robot_id;
end;
$$;

-- Hands pending commands to the robot exactly once, oldest first, and expires stale ones.
create function public.temi_remote_claim_commands(p_robot_id text, p_limit integer default 5)
returns setof public.temi_remote_commands
language sql
set search_path = ''
as $$
  with expired as (
    update public.temi_remote_commands
       set status = 'expired',
           completed_at = now(),
           message = '로봇이 15초 안에 받지 못해 실행하지 않았습니다.'
     where robot_id = p_robot_id
       and status = 'pending'
       and expires_at <= now()
    returning id
  ), claimable as (
    select id
      from public.temi_remote_commands
     where robot_id = p_robot_id
       and status = 'pending'
       and expires_at > now()
     order by id
     for update skip locked
     limit greatest(1, least(p_limit, 10))
  )
  update public.temi_remote_commands c
     set status = 'delivered',
         delivered_at = now()
    from claimable
   where c.id = claimable.id
  returning c.*;
$$;

create function public.temi_remote_enqueue(
  p_operator_id uuid,
  p_type text,
  p_args jsonb,
  p_supersede_pending boolean
)
returns public.temi_remote_commands
language plpgsql
set search_path = ''
as $$
declare
  v_operator public.temi_remote_operators;
  v_last_seen timestamptz;
  v_row public.temi_remote_commands;
begin
  select * into v_operator
    from public.temi_remote_operators
   where id = p_operator_id
     and revoked_at is null
     and (expires_at is null or expires_at > now());
  if not found then
    raise exception 'operator_invalid';
  end if;

  select last_seen_at into v_last_seen
    from public.temi_remote_robots
   where id = v_operator.robot_id;
  if v_last_seen is null or v_last_seen < now() - interval '45 seconds' then
    raise exception 'robot_offline';
  end if;

  if (
    select count(*)
      from public.temi_remote_commands
     where operator_id = p_operator_id
       and created_at > now() - interval '10 seconds'
  ) >= 15 then
    raise exception 'rate_limited';
  end if;

  if p_supersede_pending then
    update public.temi_remote_commands
       set status = 'superseded',
           completed_at = now(),
           message = '정지 명령이 먼저 처리되어 취소했습니다.'
     where robot_id = v_operator.robot_id
       and status = 'pending';
  end if;

  insert into public.temi_remote_commands (robot_id, operator_id, operator_label, type, args)
  values (v_operator.robot_id, v_operator.id, v_operator.label, p_type, coalesce(p_args, '{}'::jsonb))
  returning * into v_row;

  return v_row;
end;
$$;

revoke all on function public.temi_remote_bump_revision() from public, anon, authenticated;
revoke all on function public.temi_remote_robot_report(text, jsonb, text, jsonb) from public, anon, authenticated;
revoke all on function public.temi_remote_claim_commands(text, integer) from public, anon, authenticated;
revoke all on function public.temi_remote_enqueue(uuid, text, jsonb, boolean) from public, anon, authenticated;
grant execute on function public.temi_remote_robot_report(text, jsonb, text, jsonb) to service_role;
grant execute on function public.temi_remote_claim_commands(text, integer) to service_role;
grant execute on function public.temi_remote_enqueue(uuid, text, jsonb, boolean) to service_role;
