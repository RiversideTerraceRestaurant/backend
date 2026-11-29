-- Thai, Malay and Indonesian menu descriptions (the site now offers these languages).
-- Existing dishes are filled by the backend's translation job; until then the English text is shown.
ALTER TABLE public.menu_items
  ADD COLUMN IF NOT EXISTS description_th text,
  ADD COLUMN IF NOT EXISTS description_ms text,
  ADD COLUMN IF NOT EXISTS description_id text;
