
package com.sigo.shared.exception;

import com.sigo.programacion.api.controller.DistribucionController;
import com.sigo.programacion.application.port.in.*;
import com.sigo.programacion.application.port.out.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GlobalExceptionHandlerMvcTest {

    private MockMvc mvc;
    private DistribucionUseCase distribucion;

    @BeforeEach
    void preparar() {
        distribucion = mock(DistribucionUseCase.class);

        var controller = new DistribucionController(
                mock(UbicacionUseCase.class),
                distribucion,
                mock(DistribucionReportePdfPort.class),
                mock(DistribucionReporteExcelPort.class),
                mock(DistribucionExcelImportUseCase.class),
                mock(DistribucionExcelTurnosPreviewUseCase.class)
        );

        mvc = MockMvcBuilders
                .standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void parametroInvalidoDevuelve400() throws Exception {
        mvc.perform(get("/api/distribucion")
                .param("plazaId", "1")
                .param("anio", "2026")
                .param("mes", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        verifyNoInteractions(distribucion);
    }

    @Test
    void parametroFaltanteDevuelve400() throws Exception {
        mvc.perform(get("/api/distribucion")
                .param("plazaId", "1")
                .param("anio", "2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        verifyNoInteractions(distribucion);
    }

    @Test
    void recursoInexistenteDevuelve404() throws Exception {
        var respuesta = new GlobalExceptionHandler()
                .recursoNoEncontrado(
                    new NoResourceFoundException(
                        HttpMethod.GET, "inexistente"
                    )
                );

        assertEquals(
                HttpStatus.NOT_FOUND,
                respuesta.getStatusCode()
        );
        assertEquals(404, respuesta.getBody().get("status"));
    }

    @Test
    void metodoNoPermitidoDevuelve405() throws Exception {
        mvc.perform(delete("/api/distribucion"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(header().string(
                        "Allow", containsString("GET")
                ));
    }

    @Test
    void errorInternoRealConserva500() throws Exception {
        when(distribucion.listar(1L, 2026, 11))
                .thenThrow(new IllegalStateException(
                        "Detalle interno de prueba"
                ));

        mvc.perform(get("/api/distribucion")
                .param("plazaId", "1")
                .param("anio", "2026")
                .param("mes", "11"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message")
                        .value("Error interno del servidor"));
    }

    @Test
    void solicitudValidaConserva200() throws Exception {
        when(distribucion.listar(1L, 2026, 11))
                .thenReturn(List.of());

        mvc.perform(get("/api/distribucion")
                .param("plazaId", "1")
                .param("anio", "2026")
                .param("mes", "11"))
                .andExpect(status().isOk());

        verify(distribucion).listar(1L, 2026, 11);
    }
}
