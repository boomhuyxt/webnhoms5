package com.mycompany.webnhoms5.resources;

import com.mycompany.webnhoms5.db.DBContext;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Health check endpoint to verify connectivity to the MySQL {@code nhom5} database.
 */
@Path("db")
public class DbHealthResource {

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Response checkConnection() {
        try (Connection conn = DBContext.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT DATABASE() AS db_name, VERSION() AS mysql_version");
             ResultSet rs = stmt.executeQuery()) {

            String dbName = "";
            String version = "";
            if (rs.next()) {
                dbName = rs.getString("db_name");
                version = rs.getString("mysql_version");
            }

            JsonObject body = Json.createObjectBuilder()
                    .add("status", "connected")
                    .add("database", dbName)
                    .add("mysqlVersion", version)
                    .build();
            return Response.ok(body).build();
        } catch (SQLException e) {
            JsonObject error = Json.createObjectBuilder()
                    .add("status", "error")
                    .add("message", e.getMessage() != null ? e.getMessage() : "Database connection failed")
                    .build();
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(error).build();
        }
    }
}
