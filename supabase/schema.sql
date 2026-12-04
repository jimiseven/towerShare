-- ============================================================================
-- TowerShare / ts - Esquema de Supabase (Modo Nube)
-- Ejecutar este script completo en el SQL Editor de tu proyecto Supabase.
-- ============================================================================

-- 1. Tabla principal de sincronización (1 sola fila por usuario mediante UPSERT)
CREATE TABLE IF NOT EXISTS public.clipboard_sync (
    user_id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    content TEXT NOT NULL DEFAULT '',
    source_device TEXT NOT NULL CHECK (source_device IN ('chrome', 'android', 'windows')),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 2. Tabla ligera para Keep-Alive (evitar pausa tras 7 días en plan gratuito)
CREATE TABLE IF NOT EXISTS public.keep_alive (
    id INT PRIMARY KEY DEFAULT 1,
    last_ping TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    source TEXT DEFAULT 'github_action'
);

INSERT INTO public.keep_alive (id, last_ping, source)
VALUES (1, NOW(), 'init')
ON CONFLICT (id) DO NOTHING;

-- 3. Habilitar Row Level Security (RLS)
ALTER TABLE public.clipboard_sync ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.keep_alive ENABLE ROW LEVEL SECURITY;

-- 4. Políticas RLS estrictas: solo el dueño autenticado lee/escribe su propia fila
DROP POLICY IF EXISTS "Owner can select own clipboard" ON public.clipboard_sync;
CREATE POLICY "Owner can select own clipboard"
ON public.clipboard_sync FOR SELECT
USING (auth.uid() = user_id);

DROP POLICY IF EXISTS "Owner can insert own clipboard" ON public.clipboard_sync;
CREATE POLICY "Owner can insert own clipboard"
ON public.clipboard_sync FOR INSERT
WITH CHECK (auth.uid() = user_id);

DROP POLICY IF EXISTS "Owner can update own clipboard" ON public.clipboard_sync;
CREATE POLICY "Owner can update own clipboard"
ON public.clipboard_sync FOR UPDATE
USING (auth.uid() = user_id)
WITH CHECK (auth.uid() = user_id);

-- Política de lectura básica para keep_alive (usada por el cron con anon key)
DROP POLICY IF EXISTS "Allow read keep_alive" ON public.keep_alive;
CREATE POLICY "Allow read keep_alive"
ON public.keep_alive FOR SELECT
USING (true);

-- 5. Habilitar Supabase Realtime para la tabla clipboard_sync
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_publication_tables
        WHERE pubname = 'supabase_realtime'
          AND schemaname = 'public'
          AND tablename = 'clipboard_sync'
    ) THEN
        ALTER PUBLICATION supabase_realtime ADD TABLE public.clipboard_sync;
    END IF;
END $$;
