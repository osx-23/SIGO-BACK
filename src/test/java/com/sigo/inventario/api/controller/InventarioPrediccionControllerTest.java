package com.sigo.inventario.api.controller;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
class InventarioPrediccionControllerTest {
    @Test void calculaReposicionSinAsumirRecepcion() {
        assertEquals(new BigDecimal("38.00"), InventarioPrediccionController.reponer(
            new BigDecimal("98"),new BigDecimal("60"),new BigDecimal("120"),BigDecimal.ZERO));
    }
    @Test void evitaPedidosNegativos() {
        assertEquals(new BigDecimal("0.00"), InventarioPrediccionController.reponer(
            new BigDecimal("10"),new BigDecimal("5"),new BigDecimal("30"),BigDecimal.ZERO));
    }
}
