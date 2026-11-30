package com.sigo.inventario.api.controller;

import com.sigo.inventario.application.port.in.ObtenerInventarioUsuarioUseCase;
import com.sigo.inventario.application.security.InventarioAuthorizationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/inventario/prediccion")
@PreAuthorize("hasAnyRole('SUPERVISOR','CONTROLADOR')")
public class InventarioPrediccionController {
    private final NamedParameterJdbcTemplate jdbc;
    private final ObtenerInventarioUsuarioUseCase usuarios;
    private final InventarioAuthorizationService permisos;
    private final RestClient ml;
    private final boolean enabled;
    private final String token;

    public InventarioPrediccionController(NamedParameterJdbcTemplate jdbc,
            ObtenerInventarioUsuarioUseCase usuarios, InventarioAuthorizationService permisos,
            @Value("${sigo.ml.enabled:false}") boolean enabled,
            @Value("${sigo.ml.url:http://localhost:8000}") String url,
            @Value("${sigo.ml.internal-token:}") String token) {
        this.jdbc=jdbc; this.usuarios=usuarios; this.permisos=permisos;
        this.enabled=enabled; this.token=token;
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000); factory.setReadTimeout(20000);
        this.ml=RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    record Punto(String periodo, BigDecimal consumo) {}
    record Serie(long productoId, List<Punto> historial) {}
    record Solicitud(String corte, String periodo, List<Serie> series) {}
    public record Pronostico(long productoId, int mesesHistorico, String modelo,
        BigDecimal consumoActual, BigDecimal consumoProyectado,
        BigDecimal mae, BigDecimal maeBaseline, int mesesEvaluacion) {}
    public record Resultado(long productoId, String producto, String unidadMedida,
        BigDecimal stockActual, BigDecimal stockMinimo, boolean stockVerificado,
        BigDecimal pendiente, BigDecimal consumoProyectado, BigDecimal demandaHastaFin,
        BigDecimal stockProyectado, BigDecimal recomendado, BigDecimal recomendadoConPendientes,
        String modelo, int mesesHistorico, BigDecimal mae, BigDecimal maeBaseline,
        int mesesEvaluacion, List<Punto> historial) {}

    // Only intervals wholly within a closed local calendar month are attributed to that month.
    // Reject negative balances (unexplained inflows) and months with <80% observed coverage.
    private static final String HISTORIAL = """
        WITH lecturas AS (
          SELECT d.producto_id, i.fecha_finalizacion fecha, d.cantidad_encontrada saldo,
            LAG(i.fecha_finalizacion) OVER w anterior_fecha,
            LAG(d.cantidad_encontrada) OVER w anterior
          FROM inventario_conteo i JOIN inventario_conteo_detalle d ON d.inventario_id=i.id
          WHERE i.plaza_id=:plaza AND i.estado::text='FINALIZADO'
            AND i.fecha_finalizacion IS NOT NULL
            AND i.fecha_finalizacion >= (CAST(:desde AS date)::timestamp AT TIME ZONE 'America/Lima')
            AND i.fecha_finalizacion < (CAST(:corte AS date)::timestamp AT TIME ZONE 'America/Lima')
          WINDOW w AS (PARTITION BY d.producto_id ORDER BY i.fecha_finalizacion,i.id)
        ), intervalos AS (
          SELECT l.producto_id,
            date_trunc('month', l.fecha AT TIME ZONE 'America/Lima')::date periodo,
            EXTRACT(EPOCH FROM (l.fecha-l.anterior_fecha))/86400.0 dias,
            l.anterior + COALESCE((SELECT SUM(rd.cantidad)
              FROM inventario_pedido_recepcion_detalle rd
              JOIN inventario_pedido_recepcion r ON r.id=rd.recepcion_id
              JOIN inventario_pedido p ON p.id=r.pedido_id
              WHERE p.plaza_id=:plaza AND rd.producto_id=l.producto_id
                AND r.creado_en>l.anterior_fecha AND r.creado_en<=l.fecha),0)
            + COALESCE((SELECT SUM(t.cantidad) FROM inventario_traslado t
              WHERE t.destino_plaza_id=:plaza AND t.producto_id=l.producto_id
                AND t.estado='RECIBIDO' AND t.recibido_en>l.anterior_fecha AND t.recibido_en<=l.fecha),0)
            - COALESCE((SELECT SUM(t.cantidad) FROM inventario_traslado t
              WHERE t.origen_plaza_id=:plaza AND t.producto_id=l.producto_id
                AND t.enviado_en>l.anterior_fecha AND t.enviado_en<=l.fecha),0)
            - l.saldo consumo
          FROM lecturas l
          WHERE l.anterior_fecha IS NOT NULL AND l.fecha>l.anterior_fecha
            AND date_trunc('month',l.anterior_fecha AT TIME ZONE 'America/Lima')
                =date_trunc('month',l.fecha AT TIME ZONE 'America/Lima')
        )
        SELECT producto_id, periodo,
          ROUND(SUM(consumo)/NULLIF(SUM(dias),0) *
            EXTRACT(DAY FROM (periodo+INTERVAL '1 month - 1 day')),2) consumo
        FROM intervalos
        GROUP BY producto_id,periodo
        HAVING MIN(consumo)>=0 AND SUM(dias)>=0.8*EXTRACT(DAY FROM (periodo+INTERVAL '1 month - 1 day'))
        ORDER BY producto_id,periodo
        """;

    @GetMapping
    public List<Resultado> consultar(@RequestParam(required=false) Long plazaId,
                                     @RequestParam String periodo) {
        var u=usuarios.obtenerActual();
        Long plaza=plazaId==null?u.plazaId():plazaId;
        if(plaza==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Seleccione una plaza");
        permisos.exigirPuedeAdministrarPlaza(u,plaza);
        LocalDate hoy=LocalDate.now(ZoneId.of("America/Lima"));
        YearMonth actual=YearMonth.from(hoy), mes;
        try { mes=YearMonth.parse(periodo); }
        catch(Exception e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Periodo inválido"); }
        if(!mes.equals(actual) && !mes.equals(actual.plusMonths(1)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Solo mes actual o siguiente");
        if(!enabled || token==null || token.isBlank())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Pronósticos no habilitados");
        var params=Map.of("plaza",plaza,"corte",actual.atDay(1),"desde",actual.minusMonths(24).atDay(1),"mes",mes.atDay(1));
        var stocks=jdbc.queryForList("""
          SELECT v.producto_id, v.producto, v.unidad_medida, v.cantidad_actual,
            COALESCE(pp.stock_minimo,0) minimo,
            (v.origen_stock='CONTEO' AND c.fecha_finalizacion>=now()-INTERVAL '31 days'
              AND v.cantidad_actual>=0) verificado,
            COALESCE((SELECT SUM(GREATEST(0,d.cantidad_solicitada-COALESCE((
              SELECT SUM(rd.cantidad) FROM inventario_pedido_recepcion_detalle rd
              JOIN inventario_pedido_recepcion r ON r.id=rd.recepcion_id
              WHERE r.pedido_id=p.id AND rd.producto_id=d.producto_id),0)))
              FROM inventario_pedido p JOIN inventario_pedido_detalle d ON d.pedido_id=p.id
              WHERE p.plaza_id=:plaza AND p.periodo<CAST(:mes AS date)
                AND p.estado IN ('ENVIADO','PARCIAL') AND d.producto_id=v.producto_id),0) pendiente
          FROM v_inventario_stock_actual v
          JOIN inventario_producto_plaza pp ON pp.plaza_id=v.plaza_id AND pp.producto_id=v.producto_id
          JOIN inventario_producto pr ON pr.id=v.producto_id AND pr.activo=true
          LEFT JOIN inventario_conteo c ON c.id=v.inventario_id
          WHERE v.plaza_id=:plaza ORDER BY v.producto
          """,params);
        if(stocks.isEmpty()) return List.of();
        if(stocks.size()>500) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Máximo 500 materiales por plaza");
        Map<Long,List<Punto>> hist=new HashMap<>();
        jdbc.query(HISTORIAL,params,rs -> {
            hist.computeIfAbsent(rs.getLong("producto_id"),k->new ArrayList<>())
                .add(new Punto(rs.getDate("periodo").toLocalDate().toString(),rs.getBigDecimal("consumo")));
        });
        List<Serie> series=stocks.stream().map(s->{
            long id=((Number)s.get("producto_id")).longValue();
            return new Serie(id,hist.getOrDefault(id,List.of()));
        }).toList();
        List<Pronostico> pred;
        try {
            pred=ml.post().uri("/internal/v1/inventario/predecir").header("X-Internal-Token",token)
                .body(new Solicitud(actual.atDay(1).toString(),mes.atDay(1).toString(),series))
                .retrieve().body(new ParameterizedTypeReference<List<Pronostico>>() {});
        } catch(RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Servicio de pronóstico no disponible");
        }
        if(pred==null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Respuesta de pronóstico vacía");
        Map<Long,Pronostico> porId=new HashMap<>();
        pred.forEach(p->porId.put(p.productoId(),p));
        BigDecimal fraccion=BigDecimal.valueOf(actual.lengthOfMonth()-hoy.getDayOfMonth()+1)
                .divide(BigDecimal.valueOf(actual.lengthOfMonth()),8,RoundingMode.HALF_UP);
        return stocks.stream().map(s->{
            long id=((Number)s.get("producto_id")).longValue();
            BigDecimal stock = convertirDecimal((Number) s.get("cantidad_actual"));
            BigDecimal minimo = convertirDecimal((Number) s.get("minimo"));
            BigDecimal pendiente = convertirDecimal((Number) s.get("pendiente"));
            boolean verificado=Boolean.TRUE.equals(s.get("verificado"));
            Pronostico p=porId.get(id);
            if(p==null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Pronóstico incompleto");
            BigDecimal demanda=null, saldo=null, recomendado=null, conPendientes=null;
            if(p.consumoActual()!=null && p.consumoProyectado()!=null) {
                demanda=p.consumoActual().multiply(fraccion);
                if(!mes.equals(actual)) demanda=demanda.add(p.consumoProyectado());
                demanda=demanda.setScale(2,RoundingMode.HALF_UP);
                if(verificado) {
                    saldo=stock.subtract(demanda).setScale(2,RoundingMode.HALF_UP);
                    recomendado=reponer(demanda,minimo,stock,BigDecimal.ZERO);
                    conPendientes=reponer(demanda,minimo,stock,pendiente);
                }
            }
            return new Resultado(id,(String)s.get("producto"),(String)s.get("unidad_medida"),
                stock,minimo,verificado,pendiente,p.consumoProyectado(),demanda,saldo,recomendado,
                conPendientes,p.modelo(),p.mesesHistorico(),p.mae(),p.maeBaseline(),p.mesesEvaluacion(),
                hist.getOrDefault(id,List.of()));
        }).toList();
    }

    static BigDecimal convertirDecimal(Number valor) {
        Objects.requireNonNull(valor, "Valor numerico requerido");

        if (valor instanceof BigDecimal decimal) {
            return decimal;
        }

        return new BigDecimal(valor.toString());
    }

    static BigDecimal reponer(BigDecimal demanda, BigDecimal minimo, BigDecimal stock, BigDecimal pendiente) {
        return demanda.add(minimo).subtract(stock).subtract(pendiente)
            .max(BigDecimal.ZERO).setScale(2,RoundingMode.CEILING);
    }
}
