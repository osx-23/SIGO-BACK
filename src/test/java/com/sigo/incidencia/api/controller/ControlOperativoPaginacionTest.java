package com.sigo.incidencia.api.controller;

import com.sigo.incidencia.application.port.out.IncidenciaStoragePort;
import com.sigo.security.application.port.in.UsuarioActualUseCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ControlOperativoPaginacionTest {
    @Mock JdbcTemplate jdbc;
    @Mock UsuarioActualUseCase usuarioActual;
    @Mock IncidenciaStoragePort storage;
    @InjectMocks ControlOperativoController controller;

    @Test
    void paginaPosteriorAlLimiteHistoricoDe500EsConsultable() {
        LocalDate desde = LocalDate.of(2026, 1, 1);
        LocalDate hasta = LocalDate.of(2026, 12, 31);
        when(jdbc.queryForObject(contains("count(*)"), eq(Long.class),
                any(Object[].class))).thenReturn(501L);
        when(jdbc.queryForList(contains("limit ? offset ?"),
                any(Object[].class))).thenReturn(List.of(Map.of("id", 501L)));

        var resultado = controller.listarPaginado(null, null, null, desde, hasta, 50, 10);

        assertEquals(501, resultado.total());
        assertEquals(51, resultado.totalPaginas());
        assertEquals(50, resultado.pagina());
        assertEquals(1, resultado.registros().size());
        verify(jdbc).queryForList(contains("limit ? offset ?"),
                eq(desde), eq(hasta), eq(10), eq(500L));
    }

    @Test
    void paginaFueraDeRangoNoConsultaRegistros() {
        when(jdbc.queryForObject(contains("count(*)"), eq(Long.class),
                any(Object[].class))).thenReturn(12L);

        var resultado = controller.listarPaginado(null, null, null,
                LocalDate.of(2026, 11, 1),
                LocalDate.of(2026, 11, 30), 2, 10);

        assertEquals(12, resultado.total());
        assertEquals(2, resultado.totalPaginas());
        assertTrue(resultado.registros().isEmpty());
        verify(jdbc, never()).queryForList(anyString(), any(Object[].class));
    }

    @Test
    void rechazaTamanoExcesivo() {
        assertThrows(ResponseStatusException.class,
                () -> controller.listarPaginado(null, null, null,
                        LocalDate.of(2026, 11, 1),
                        LocalDate.of(2026, 11, 30), 0, 101));
        verifyNoInteractions(jdbc);
    }

    @Test
    void soloReportesDePrialeAdmitenSubdivision() {
        for (String codigo : new String[]{"P6", "P7"}) {
            var r = reporte(codigo, "Carga vehicular");
            assertDoesNotThrow(() -> ControlOperativoController.validarPriale(r, "P6 y P7"));
            assertThrows(ResponseStatusException.class, () -> ControlOperativoController.validarPriale(r, "P5"));
        }
        for (String codigo : new String[]{null, "P8"})
            assertThrows(ResponseStatusException.class, () ->
                ControlOperativoController.validarPriale(reporte(codigo, ""), "P6 y P7"));
        assertThrows(ResponseStatusException.class, () ->
            ControlOperativoController.validarPriale(reporte("P6", "Fluida"), "P6 y P7"));
        assertDoesNotThrow(() -> ControlOperativoController.validarPriale(reporte(null, "Fluida"), "P5"));
    }

    private ControlOperativoController.ReporteInput reporte(String codigo, String situacion) {
        return new ControlOperativoController.ReporteInput(5L, 1L, "REPORTE", null, null,
            LocalDate.now(), java.time.LocalTime.NOON, situacion, "", "", "", null, codigo);
    }
}
