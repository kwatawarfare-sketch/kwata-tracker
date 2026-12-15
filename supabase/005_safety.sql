-- Kwata 1.8: Walk Me Home, Places, hidden SOS audio, SOS push
create extension if not exists pg_cron;

create table if not exists public.walks (
  id bigserial primary key,
  user_id uuid not null references auth.users(id) on delete cascade,
  dest_name text, dest_lat double precision not null, dest_lng double precision not null,
  eta timestamptz not null, route jsonb,
  status text not null default 'active' check (status in ('active','arrived','overdue','cancelled')),
  started_at timestamptz not null default now(), updated_at timestamptz not null default now(), ended_at timestamptz
);
create index if not exists walks_user on public.walks(user_id, started_at desc);
create index if not exists walks_active on public.walks(status, eta) where status = 'active';

create table if not exists public.places (
  id bigserial primary key,
  user_id uuid not null references auth.users(id) on delete cascade,
  name text not null, kind text not null default 'other',
  lat double precision not null, lng double precision not null, radius int not null default 150,
  created_at timestamptz not null default now()
);

create table if not exists public.place_events (
  id bigserial primary key,
  user_id uuid not null references auth.users(id) on delete cascade,
  place_id bigint references public.places(id) on delete set null,
  place_name text, kind text not null check (kind in ('arrive','leave')),
  created_at timestamptz not null default now()
);

alter table public.sos_events add column if not exists audio_path text;
alter table public.sos_events add column if not exists silent boolean not null default false;
alter table public.sos_events add column if not exists reason text;

alter table public.walks enable row level security;
alter table public.places enable row level security;
alter table public.place_events enable row level security;

drop policy if exists wk_ins on public.walks; create policy wk_ins on public.walks for insert to authenticated with check (user_id = auth.uid());
drop policy if exists wk_upd on public.walks; create policy wk_upd on public.walks for update to authenticated using (user_id = auth.uid()) with check (user_id = auth.uid());
drop policy if exists wk_sel on public.walks; create policy wk_sel on public.walks for select to authenticated using (public.in_my_circle(user_id));

drop policy if exists pl_all on public.places; create policy pl_all on public.places for all to authenticated using (user_id = auth.uid()) with check (user_id = auth.uid());
drop policy if exists pl_sel on public.places; create policy pl_sel on public.places for select to authenticated using (public.in_my_circle(user_id));

drop policy if exists pe_ins on public.place_events; create policy pe_ins on public.place_events for insert to authenticated with check (user_id = auth.uid());
drop policy if exists pe_sel on public.place_events; create policy pe_sel on public.place_events for select to authenticated using (public.in_my_circle(user_id));

do $$ begin
  begin alter publication supabase_realtime add table public.walks; exception when others then null; end;
  begin alter publication supabase_realtime add table public.place_events; exception when others then null; end;
end $$;

-- overdue walks are flagged by the server even if the walker's phone dies
select cron.unschedule('kwata-walk-overdue') where exists (select 1 from cron.job where jobname = 'kwata-walk-overdue');
select cron.schedule('kwata-walk-overdue', '* * * * *',
  $$update public.walks set status = 'overdue', updated_at = now() where status = 'active' and eta + interval '10 minutes' < now()$$);

-- 30-second hidden-SOS recordings: private, owner + circle can listen
insert into storage.buckets (id, name, public) values ('sos-audio', 'sos-audio', false) on conflict (id) do nothing;
drop policy if exists sos_audio_insert on storage.objects;
create policy sos_audio_insert on storage.objects for insert to authenticated
  with check (bucket_id = 'sos-audio' and (storage.foldername(name))[1] = auth.uid()::text);
drop policy if exists sos_audio_select on storage.objects;
create policy sos_audio_select on storage.objects for select to authenticated
  using (bucket_id = 'sos-audio' and public.in_my_circle(((storage.foldername(name))[1])::uuid));
