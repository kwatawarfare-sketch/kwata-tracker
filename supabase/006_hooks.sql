-- Kwata: webhooks call send-buzz with a shared secret from Supabase Vault (no API key in headers)
create or replace function public.kwata_push_hook() returns trigger language plpgsql security definer set search_path = public, extensions as $$
declare s text; body jsonb;
begin
  select decrypted_secret into s from vault.decrypted_secrets where name = 'kwata_hook_secret';
  body := jsonb_build_object('type', TG_OP, 'table', TG_TABLE_NAME, 'schema', TG_TABLE_SCHEMA,
    'record', to_jsonb(NEW), 'old_record', case when TG_OP = 'UPDATE' then to_jsonb(OLD) else null end);
  perform net.http_post(url := 'https://otemiymlkjuakqpgalwg.supabase.co/functions/v1/send-buzz', body := body,
    headers := jsonb_build_object('Content-Type', 'application/json', 'x-kwata-hook', s), timeout_milliseconds := 5000);
  return NEW;
end $$;
revoke all on function public.kwata_push_hook() from public, anon, authenticated;
drop trigger if exists buzz_push on public.buzzes;
create trigger buzz_push after insert on public.buzzes for each row execute function public.kwata_push_hook();
drop trigger if exists theft_push on public.theft_events;
create trigger theft_push after insert on public.theft_events for each row execute function public.kwata_push_hook();
drop trigger if exists walk_push on public.walks;
create trigger walk_push after insert or update of status on public.walks for each row execute function public.kwata_push_hook();
drop trigger if exists place_push on public.place_events;
create trigger place_push after insert on public.place_events for each row execute function public.kwata_push_hook();
drop trigger if exists sos_push on public.sos_events;
create trigger sos_push after insert or update of audio_path on public.sos_events for each row execute function public.kwata_push_hook();
