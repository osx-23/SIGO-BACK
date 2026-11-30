
package com.sigo.inventario.api.controller;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InventarioPrediccionControllerTest {

    @Test
    void calculaReposicionSinAsumirRecepcion() {
        assertEquals(
            new BigDecimal("38.00"),
            InventarioPrediccionController.reponer(
                new BigDecimal("98"),
                new BigDecimal("60"),
                new BigDecimal("120"),
                BigDecimal.ZERO
            )
        );
    }

    @Test
    void evitaPedidosNegativos() {
        assertEquals(
            new BigDecimal("0.00"),
            InventarioPrediccionController.reponer(
                new BigDecimal("10"),
                new BigDecimal("5"),
                new BigDecimal("30"),
                BigDecimal.ZERO
            )
        );
    }

    @Test
    void convierteIntegerCorrectamente() {
        assertEquals(
            new BigDecimal("15"),
            InventarioPrediccionController.convertirDecimal(15)
        );
    }

    @Test
    void convierteLongCorrectamente() {
        assertEquals(
            new BigDecimal("3000000000"),
            InventarioPrediccionController.convertirDecimal(3000000000L)
        );
    }

    @Test
    void conservaPrecisionDecimal() {
        assertEquals(
            new BigDecimal("15.75"),
            InventarioPrediccionController.convertirDecimal(
                new BigDecimal("15.75")
            )
        );
    }
}
