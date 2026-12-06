-- When the 22:00 job sent the guest the WhatsApp rating form for this booking (sent once per booking).
ALTER TABLE public.bookings ADD COLUMN IF NOT EXISTS rating_requested_at timestamptz;
