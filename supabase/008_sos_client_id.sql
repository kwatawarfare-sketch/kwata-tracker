-- 1.9.0: every SOS carries the phone's own event id, so retries (WorkManager, network callbacks) never create a second alert.
alter table public.sos_events add column if not exists client_id uuid;
create unique index if not exists sos_events_client_id on public.sos_events(client_id) where client_id is not null;
