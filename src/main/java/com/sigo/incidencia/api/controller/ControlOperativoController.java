package com.sigo.incidencia.api.controller;

import com.sigo.incidencia.application.port.out.IncidenciaStoragePort;
import com.sigo.security.application.port.in.UsuarioActualUseCase;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * TRAZA integrado en SIGO: reportes operativos separados de incidencias.
 * Usa catálogos existentes, autenticación SIGO y almacenamiento de evidencias Cloudinary.
 */
@RestController
@RequestMapping("/api/incidencias/control-operativo")
@PreAuthorize("hasAnyRole('SUPERVISOR','CONTROLADOR')")
@RequiredArgsConstructor
public class ControlOperativoController {
    private final JdbcTemplate jdbc;
    private final UsuarioActualUseCase usuarioActual;
    private final IncidenciaStoragePort storage;

    public record ReporteInput(
        @NotNull Long plazaId, @NotNull Long turnoId,
        @NotBlank String tipo, Long viaId, Long responsableId,
        @NotNull LocalDate fecha, @NotNull LocalTime hora,
        @Size(max=60) String situacion, @Size(max=60) String ingreso,
        @Size(max=120) String incidente, @Size(max=10000) String descripcion,
        @Min(0) @Max(50000) Integer colaMetros, String plazaReporte
    ) {}

    private static final String BASE = """
        select r.id, r.plaza_id as "plazaId", coalesce(r.plaza_reporte,p.codigo) as "plazaCodigo",
               r.plaza_reporte as "plazaReporte",
        r.turno_id as "turnoId", trim(t.codigo) as "turnoCodigo",
        r.via_id as "viaId", v.numero as "viaNumero", r.registrado_por_id as "registradoPorId",
        tr.nombre_completo as "registradoPor",
        coalesce(r.responsable_id,r.registrado_por_id) as "responsableId",
        coalesce(resp.nombre_completo,tr.nombre_completo) as "responsableNombre", r.tipo,
        r.fecha::text as fecha, to_char(r.hora,'HH24:MI') as hora,
        r.situacion, r.ingreso, r.incidente, r.cola_metros as "colaMetros",
        r.descripcion, r.estado, r.creado_en as "creadoEn",
        r.actualizado_en as "actualizadoEn"
        from public.control_operativo_reportes r
        join public.plazas p on p.id=r.plaza_id
        join public.turnos t on t.id=r.turno_id
        join public.trabajadores tr on tr.id=r.registrado_por_id
        left join public.trabajadores resp on resp.id=r.responsable_id
        left join public.vias v on v.id=r.via_id
        """;

    private UsuarioActualUseCase.UsuarioActual actual() {
        return usuarioActual.requireActual();
    }

    private boolean existe(String sql, Object... params) {
        return jdbc.queryForObject(sql, Integer.class, params) > 0;
    }

    @GetMapping("/responsables")
    @Transactional(readOnly = true)
    public List<Map<String,Object>> responsables() {
        actual(); // Exige sesión SIGO; la anotación restringe a supervisor/controlador.
        return jdbc.queryForList("""
            select t.id, t.nombre_completo as "nombreCompleto"
            from public.trabajadores t
            where t.activo=true and t.rol_sistema in ('SUPERVISOR','CONTROLADOR')
            order by t.nombre_completo, t.id
            """);
    }

    private Long validarResponsable(Long id, UsuarioActualUseCase.UsuarioActual u) {
        Long elegido = id == null ? u.id() : id;
        if (!existe("""
            select count(*) from public.trabajadores
            where id=? and activo=true and rol_sistema in ('SUPERVISOR','CONTROLADOR')
            """, elegido)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Selecciona un responsable activo con rol controlador o supervisor");
        }
        return elegido;
    }

    private static void filtrarPlazaReporte(StringBuilder sql, List<Object> args, String codigo) {
        if (codigo == null) return;
        if (!List.of("P6", "P7").contains(codigo))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Plaza de reporte inválida");
        sql.append(" and r.plaza_reporte=?");
        args.add(codigo);
    }

    private static void validarOpcion(String valor, List<String> opciones) {
        if (valor != null && !valor.isBlank() && !opciones.contains(valor))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Opción inválida para Prialé");
    }

    static void validarPriale(ReporteInput r, String codigo) {
        if (!"REPORTE".equals(r.tipo()) || !"P6 y P7".equals(codigo)) {
            if (r.plazaReporte() != null)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La subdivisión solo aplica a reportes de Prialé");
            return;
        }
        if (!"P6".equals(r.plazaReporte()) && !"P7".equals(r.plazaReporte()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona P6 o P7");
        validarOpcion(r.situacion(), List.of(
            "Plaza fluida",
            "Carga vehicular",
            "Tráfico en contra"));
        validarOpcion(r.ingreso(), List.of(
            "Personal completo, vías abiertas",
            "Personal incompleto, vía cerrada",
            "Falla del sistema, vía cerrada",
            "Incidente, agresiones, reclamos",
            "Daño al patrimonio, vía cerrada"));
        validarOpcion(r.incidente(), List.of(
            "Vía libre al sur OK",
            "Problemas en la vía libre",
            "Operativo PNP Tránsito",
            "Operativo ATU",
            "Cierre por paso de comitiva"));
    }

    private void validar(ReporteInput r) {
        // El rol se valida en @PreAuthorize y la plaza debe existir y estar activa.
        if (!List.of("REPORTE","MEDICION").contains(r.tipo()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Tipo inválido");
        if (r.colaMetros()==null && "MEDICION".equals(r.tipo()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Indica el tamaño de cola");
        String codigo = jdbc.queryForObject("select max(trim(codigo)) from public.plazas where id=? and activo=true", String.class, r.plazaId());
        if (codigo == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Plaza inexistente o inactiva");
        validarPriale(r, codigo);
        // El turno se sugiere por hora en Angular, pero el controlador puede corregirlo.
        if (!existe("select count(*) from public.turnos where id=? and trim(codigo) in ('A','B','C')",
                r.turnoId()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Selecciona un turno válido (A, B o C)");
        if (r.viaId()!=null && !existe(
                "select count(*) from public.vias where id=? and plaza_id=? and activa=true",
                r.viaId(),r.plazaId()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"La vía no pertenece a la plaza");
    }

    private Long plazaGuardada(Long id) {
        var ids=jdbc.queryForList(
            "select plaza_id from public.control_operativo_reportes where id=?",Long.class,id);
        if (ids.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Reporte no encontrado");
        return ids.get(0);
    }

    /**
     * Estadísticas para el dashboard: se agregan en PostgreSQL sin el límite
     * de 500 registros del historial. Un día con mediciones pero sin reportes
     * sigue aportando a la serie de cola máxima.
     */
    public record DiaDashboard(
        String fecha, Integer colaMaxima, long incidencias, long mediciones
    ) {}

    public record DiaTurnoDashboard(
        String fecha, String turno, Integer colaMaxima, long registros, long mediciones,
        Long reporteId, String hora, String plazaCodigo, String responsableNombre,
        String situacion, String ingreso, String incidente
    ) {}

    public record DashboardResumen(
        long incidenciasRegistradas, int colaMaxima,
        double promedioMaximos, List<DiaDashboard> dias,
        List<DiaTurnoDashboard> turnos
    ) {}

    public record DetalleDashboardDia(
        String fecha, List<Map<String,Object>> reportes, List<Map<String,Object>> evidencias
    ) {}

    @GetMapping("/dashboard")
    @Transactional(readOnly=true)
    public DashboardResumen dashboard(
        @RequestParam(required=false) String plazaReporte,
        @RequestParam(required=false) Long plazaId,
        @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate inicio,
        @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate fin
    ) {
        actual();
        LocalDate hasta = fin == null ? LocalDate.now(ZoneId.of("America/Lima")) : fin;
        LocalDate desde = inicio == null ? hasta.minusDays(29) : inicio;
        if (desde.isAfter(hasta)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "La fecha inicial no puede ser posterior a la final");
        }

        // Ambos roles autorizados pueden consultar cualquier plaza o todas.
        Long plaza = plazaId;
        var sql = new StringBuilder("""
            select r.fecha, count(*) filter (where r.tipo='REPORTE') as incidencias,
                   count(r.cola_metros) as mediciones,
                   max(r.cola_metros) as cola_maxima
            from public.control_operativo_reportes r
            where r.fecha >= ? and r.fecha <= ?
            """);
        var args = new ArrayList<Object>();
        args.add(desde);
        args.add(hasta);
        if (plaza != null) {
            sql.append(" and r.plaza_id = ?");
            args.add(plaza);
        }
        filtrarPlazaReporte(sql, args, plazaReporte);
        sql.append(" group by r.fecha order by r.fecha");

        List<DiaDashboard> dias = jdbc.query(sql.toString(), (rs, row) ->
            new DiaDashboard(
                rs.getDate("fecha").toLocalDate().toString(),
                (Integer) rs.getObject("cola_maxima"),
                rs.getLong("incidencias"),
                rs.getLong("mediciones")
            ), args.toArray());

        long incidencias = dias.stream().mapToLong(DiaDashboard::incidencias).sum();
        int maxima = dias.stream().filter(d -> d.colaMaxima() != null)
            .mapToInt(DiaDashboard::colaMaxima).max().orElse(0);
        double promedio = dias.stream().filter(d -> d.colaMaxima() != null)
            .mapToInt(DiaDashboard::colaMaxima).average().orElse(0);
        // Serie separada por turno: un máximo diario por A, B y C.
        var serieSql = new StringBuilder("""
            select g.fecha, g.turno, g.registros, g.mediciones, g.cola_maxima,
                   ref.id as referencia_id, to_char(ref.hora, 'HH24:MI') as hora,
                   coalesce(ref.plaza_reporte,p.codigo) as plaza_codigo,
                   coalesce(resp.nombre_completo,registrador.nombre_completo) as responsable_nombre,
                   ref.situacion, ref.ingreso, ref.incidente
            from (
                select r.fecha, trim(t.codigo) as turno, count(*) as registros,
                       count(r.cola_metros) as mediciones, max(r.cola_metros) as cola_maxima,
                       (array_agg(r.id order by r.cola_metros desc nulls last,
                                               r.hora desc,r.id desc))[1] as referencia_id
                from public.control_operativo_reportes r
                join public.turnos t on t.id=r.turno_id
                where r.fecha >= ? and r.fecha <= ?
                """);
        var serieArgs = new ArrayList<Object>();
        serieArgs.add(desde);
        serieArgs.add(hasta);
        if (plaza != null) {
            serieSql.append(" and r.plaza_id=?");
            serieArgs.add(plaza);
        }
        filtrarPlazaReporte(serieSql, serieArgs, plazaReporte);
        serieSql.append("""
                group by r.fecha,trim(t.codigo)
            ) g
            join public.control_operativo_reportes ref on ref.id=g.referencia_id
            join public.plazas p on p.id=ref.plaza_id
            join public.trabajadores registrador on registrador.id=ref.registrado_por_id
            left join public.trabajadores resp on resp.id=ref.responsable_id
            where g.turno in ('A','B','C')
            order by g.fecha,g.turno
            """);
        List<DiaTurnoDashboard> turnos = jdbc.query(
            serieSql.toString(), (rs, row) -> new DiaTurnoDashboard(
                rs.getDate("fecha").toLocalDate().toString(), rs.getString("turno"),
                (Integer) rs.getObject("cola_maxima"), rs.getLong("registros"),
                rs.getLong("mediciones"), rs.getLong("referencia_id"),
                rs.getString("hora"), rs.getString("plaza_codigo"),
                rs.getString("responsable_nombre"), rs.getString("situacion"),
                rs.getString("ingreso"), rs.getString("incidente")
            ), serieArgs.toArray());

        return new DashboardResumen(incidencias, maxima, promedio, dias, turnos);
    }

    /**
     * Detalle de todas las evidencias del día solicitado. Supervisores y
     * controladores pueden filtrar por plaza o consultar todas.
     */
    @GetMapping("/dashboard/dia")
    @Transactional(readOnly=true)
    public DetalleDashboardDia dashboardDia(
        @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate fecha,
        @RequestParam(required=false) String plazaReporte,
        @RequestParam(required=false) Long plazaId
    ) {
        actual();
        // Ambos roles autorizados pueden consultar cualquier plaza o todas.
        Long plaza = plazaId;

        var sql = new StringBuilder(BASE+" where r.fecha=?");
        var params = new ArrayList<Object>();
        params.add(fecha);
        if (plaza != null) {sql.append(" and r.plaza_id=?");params.add(plaza);}
        filtrarPlazaReporte(sql, params, plazaReporte);
        sql.append(" order by r.hora,r.id");
        List<Map<String,Object>> reportes = jdbc.queryForList(sql.toString(),params.toArray());

        var evidSql = new StringBuilder("""
            select e.id,e.reporte_id as "reporteId",e.categoria,
                   e.url_archivo as "urlArchivo",e.creado_en as "creadoEn"
            from public.control_operativo_evidencias e
            join public.control_operativo_reportes r on r.id=e.reporte_id
            where r.fecha=?
            """);
        var evidParams = new ArrayList<Object>();
        evidParams.add(fecha);
        if (plaza != null) {evidSql.append(" and r.plaza_id=?");evidParams.add(plaza);}
        filtrarPlazaReporte(evidSql, evidParams, plazaReporte);
        evidSql.append(" order by e.reporte_id,e.id");
        List<Map<String,Object>> evidencias=jdbc.queryForList(evidSql.toString(),evidParams.toArray());
        return new DetalleDashboardDia(fecha.toString(),reportes,evidencias);
    }

    @GetMapping
    @Transactional(readOnly=true)
    public List<Map<String,Object>> listar(
        @RequestParam(required=false) String plazaReporte,
        @RequestParam(required=false) Long plazaId,
        @RequestParam(required=false) String tipo,
        @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate inicio,
        @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate fin) {
        actual();
        // Los controladores también pueden consultar el historial de todas las plazas.
        Long plaza = plazaId;
        var sql=new StringBuilder(BASE+" where r.fecha>=? and r.fecha<=?");
        var args=new ArrayList<Object>();
        var hasta=fin==null?LocalDate.now():fin;
        var desde=inicio==null?hasta.minusDays(30):inicio;
        if (desde.isAfter(hasta))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Rango de fechas inválido");
        args.add(desde);args.add(hasta);
        if (plaza!=null) {sql.append(" and r.plaza_id=?");args.add(plaza);}
        filtrarPlazaReporte(sql, args, plazaReporte);
        if (tipo!=null && !tipo.isBlank()) {
            if (!List.of("REPORTE","MEDICION").contains(tipo))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Tipo inválido");
            sql.append(" and r.tipo=?");args.add(tipo);
        }
        sql.append(" order by r.fecha desc,r.hora desc,r.id desc limit 500");
        return jdbc.queryForList(sql.toString(),args.toArray());
    }

    /**
     * Historial completo paginado: no hereda el límite de 500 de la API
     * antigua. Los filtros se aplican al total y a los registros mostrados.
     */
    public record PaginaControlOperativo(
        List<Map<String,Object>> registros, long total, int pagina,
        int tamano, long totalPaginas
    ) {}

    @GetMapping("/pagina")
    @Transactional(readOnly=true)
    public PaginaControlOperativo listarPaginado(
        @RequestParam(required=false) String plazaReporte,
        @RequestParam(required=false) Long plazaId,
        @RequestParam(required=false) String tipo,
        @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate inicio,
        @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate fin,
        @RequestParam(defaultValue="0") int pagina,
        @RequestParam(defaultValue="10") int tamano
    ) {
        actual();
        if (pagina < 0 || tamano < 1 || tamano > 100 || (long) pagina * tamano > Integer.MAX_VALUE)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Paginación inválida: página desde 0 y tamaño entre 1 y 100");
        LocalDate hasta = fin == null ? LocalDate.now(ZoneId.of("America/Lima")) : fin;
        LocalDate desde = inicio == null ? hasta.minusDays(30) : inicio;
        if (desde.isAfter(hasta))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Rango de fechas inválido");
        var condiciones = new StringBuilder(" where r.fecha>=? and r.fecha<=?");
        var args = new ArrayList<Object>();
        args.add(desde);
        args.add(hasta);
        if (plazaId != null) {
            condiciones.append(" and r.plaza_id=?");
            args.add(plazaId);
        }
        filtrarPlazaReporte(condiciones, args, plazaReporte);
        if (tipo != null && !tipo.isBlank()) {
            if (!List.of("REPORTE", "MEDICION").contains(tipo))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Tipo inválido");
            condiciones.append(" and r.tipo=?");
            args.add(tipo);
        }
        Long cuenta = jdbc.queryForObject(
                "select count(*) from public.control_operativo_reportes r" + condiciones,
                Long.class, args.toArray());
        long total = cuenta == null ? 0 : cuenta;
        long paginas = (total + tamano - 1) / tamano;
        if ((long) pagina * tamano >= total) {
            return new PaginaControlOperativo(List.of(), total, pagina, tamano, paginas);
        }
        var sql = BASE + condiciones +
                " order by r.fecha desc,r.hora desc,r.id desc limit ? offset ?";
        args.add(tamano);
        args.add((long) pagina * tamano);
        return new PaginaControlOperativo(
                jdbc.queryForList(sql, args.toArray()), total, pagina, tamano, paginas);
    }

    @GetMapping("/{id}")
    @Transactional(readOnly=true)
    public Map<String,Object> obtener(@PathVariable Long id) {
        actual(); // Las consultas de detalle permiten todas las plazas a ambos roles.
        var items=jdbc.queryForList(BASE+" where r.id=?",id);
        if(items.isEmpty())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Reporte no encontrado");
        return items.get(0);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String,Object> crear(@Valid @RequestBody ReporteInput r) {
        var u=actual();
        validar(r);
        Long responsable = validarResponsable(r.responsableId(), u);
        Long id=jdbc.queryForObject("""
            insert into public.control_operativo_reportes
            (plaza_id,turno_id,via_id,registrado_por_id,responsable_id,tipo,fecha,hora,situacion,ingreso,
             incidente,cola_metros,descripcion,plaza_reporte)
            values (?,?,?,?,?,?,?,?,?,?,?,?,?,?) returning id
            """,Long.class,r.plazaId(),r.turnoId(),r.viaId(),u.id(),responsable,r.tipo(),r.fecha(),r.hora(),
            txt(r.situacion()),txt(r.ingreso()),txt(r.incidente()),r.colaMetros(),
            txt(r.descripcion()),r.plazaReporte());
        return obtener(id);
    }

    @PutMapping("/{id}")
    @Transactional
    public Map<String,Object> actualizar(@PathVariable Long id,
                                            @Valid @RequestBody ReporteInput r) {
        var u=actual();
        plazaGuardada(id); // Comprobar existencia; se permite editar otras plazas.
        validar(r);
        Long responsable = r.responsableId() == null ? null
            : validarResponsable(r.responsableId(),u);
        jdbc.update("""
            update public.control_operativo_reportes
            set plaza_id=?,turno_id=?,via_id=?,tipo=?,fecha=?,hora=?,situacion=?,ingreso=?,
                incidente=?,cola_metros=?,descripcion=?,plaza_reporte=?,
                responsable_id=coalesce(?,responsable_id),actualizado_en=now()
            where id=?
            """,r.plazaId(),r.turnoId(),r.viaId(),r.tipo(),r.fecha(),r.hora(),
            txt(r.situacion()),txt(r.ingreso()),txt(r.incidente()),r.colaMetros(),
            txt(r.descripcion()),r.plazaReporte(),responsable,id);
        return obtener(id);
    }

    @GetMapping("/{id}/evidencias")
    @Transactional(readOnly=true)
    public List<Map<String,Object>> evidencias(@PathVariable Long id) {
        actual(); // Las evidencias de lectura permiten todas las plazas a ambos roles.
        plazaGuardada(id); // Mantener 404 para reportes inexistentes.
        return jdbc.queryForList("""
            select id,reporte_id as "reporteId",categoria,
                   url_archivo as "urlArchivo",creado_en as "creadoEn"
            from public.control_operativo_evidencias where reporte_id=?
            order by id
            """,id);
    }

    @PostMapping("/{id}/evidencias")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String,Object> subir(@PathVariable Long id,
        @RequestParam(defaultValue="PLAZA") String categoria,
        @RequestParam("file") MultipartFile file) throws IOException {
        actual(); // Supervisores y controladores pueden gestionar evidencias de cualquier plaza.
        plazaGuardada(id); // Mantener 404 para reportes inexistentes.
        if (!List.of("PLAZA","INGRESO","INCIDENTE","COLA").contains(categoria))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Categoría inválida");
        if (file.isEmpty() || file.getSize()>10*1024*1024 ||
            file.getContentType()==null ||
            !List.of("image/jpeg","image/png","image/webp").contains(file.getContentType()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Solo imágenes JPG, PNG o WEBP hasta 10 MB");
        Integer cantidad=jdbc.queryForObject("""
            select count(*) from public.control_operativo_evidencias where reporte_id=?
            """,Integer.class,id);
        if (cantidad>=5)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Máximo 5 evidencias por reporte");
        var subida=storage.subir(file.getBytes(),file.getContentType());
        try {
            Long evidenciaId=jdbc.queryForObject("""
                insert into public.control_operativo_evidencias
                (reporte_id,categoria,url_archivo,public_id) values (?,?,?,?) returning id
                """,Long.class,id,categoria,subida.urlArchivo(),subida.publicId());
            return Map.of("id",evidenciaId,"urlArchivo",subida.urlArchivo(),
                          "categoria",categoria);
        } catch(RuntimeException e) {
            storage.eliminar(subida.publicId());
            throw e;
        }
    }

    @DeleteMapping("/{id}/evidencias/{evidenciaId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void eliminarEvidencia(@PathVariable Long id,@PathVariable Long evidenciaId) {
        actual(); // Supervisores y controladores pueden gestionar evidencias de cualquier plaza.
        plazaGuardada(id); // Mantener 404 para reportes inexistentes.
        var items=jdbc.queryForList("""
            select public_id from public.control_operativo_evidencias where id=? and reporte_id=?
            """,String.class,evidenciaId,id);
        if (items.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Evidencia no encontrada");
        jdbc.update("delete from public.control_operativo_evidencias where id=? and reporte_id=?",evidenciaId,id);
        storage.eliminar(items.get(0));
    }

    private static String txt(String value) { return value==null?"":value.trim(); }
}
