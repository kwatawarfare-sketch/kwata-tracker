-- Device keys let the phone's background SOS service raise an SOS without a (short-lived) login token.
create table if not exists public.sos_devices (
  id bigserial primary key,
  user_id uuid not null references auth.users(id) on delete cascade,
  secret_hash text not null unique,
  created_at timestamptz not null default now(),
  last_used timestamptz
);
alter table public.sos_devices enable row level security; -- no policies: only the sos-device function (secret key) reads it
create index if not exists sos_devices_user on public.sos_devices(user_id);
