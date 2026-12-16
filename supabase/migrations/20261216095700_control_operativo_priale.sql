-- Los reportes anteriores y las mediciones conservan NULL.
alter table public.control_operativo_reportes
    add column if not exists plaza_reporte varchar(2);

do $$
declare
    priale_id bigint;
begin
    select id into strict priale_id from public.plazas where trim(codigo) = 'P6 y P7';
    if not exists (select 1 from pg_constraint
        where conrelid = 'public.control_operativo_reportes'::regclass
          and conname = 'control_operativo_priale_check') then
        execute format('alter table public.control_operativo_reportes
            add constraint control_operativo_priale_check check (
                plaza_reporte is null or (tipo = ''REPORTE'' and plaza_id = %L
                and plaza_reporte in (''P6'', ''P7'')))', priale_id);
    end if;
end $$;
