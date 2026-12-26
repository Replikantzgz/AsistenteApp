package com.iatualcance.alfred

import com.iatualcance.alfred.data.Backup
import com.iatualcance.alfred.data.Note
import com.iatualcance.alfred.data.Task
import com.iatualcance.alfred.google.Http
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupTest {
    @Test fun roundTripThroughJsonElement() {
        val b = Backup(listOf(Note(id = "n1", title = "Venta Felipe", content = "x")), listOf(Task(id = "t1", title = "Preguntar a Raúl")), emptyList())
        val text = Http.json.encodeToString(Backup.serializer(), b)
        val obj = Http.json.parseToJsonElement(text)
        val back = Http.json.decodeFromJsonElement(Backup.serializer(), obj)
        assertEquals("Venta Felipe", back.notas.single().title); assertEquals("t1", back.tareas.single().id); assertEquals(0, back.plantillas.size)
    }
}
