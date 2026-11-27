package ci.sysde.plantation;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Lecture des plantations dans {@code plantation.v_plantation} (la vue ne montre ni le contact ni le numéro de pièce du
 * planteur, ni les plantations supprimées). Aucune règle d'accès ici : c'est {@link PlantationService} qui choisit les lots.
 */
@Repository
class PlantationRepository {

    /** Une plantation avec son contour, pour la carte : anneau extérieur du plus grand polygone, sommets {@code [latitude, longitude]}. */
    record Carte(PlantationLue p, List<double[]> polygone) {
    }

    private static final String COLONNES = """
            v.id_plantation, v.num_nat_plantation, v.nom_plantation, v.code_plantation, v.operateur_id, v.operateur_acronyme,
            v.num_nat_planteur, v.code_planteur, v.nom_planteur, v.lot_id, v.numero_lot, v.secteur_id, v.ref_secteur,
            v.section_id, v.ref_section, v.nom_section, v.code_geo, (v.statut = 'GEOREFERENCEE') as georeferencee,
            v.superficie_ha, v.village, v.clone, v.annee_planting, v.annee_saignee, v.annee_destruction, v.stade
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    PlantationRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Plantations des lots donnés. {@code q} : recherche (accents et casse ignorés) dans le code, le numéro national, le nom,
     * le planteur et le village. {@code stade} : JEUNE, SAIGNEE ou DETRUITE ; {@code sansDetruites} : écarte les détruites.
     * Au plus {@code limite} lignes.
     */
    List<PlantationLue> lister(Collection<UUID> lotIds, String q, String stade, boolean sansDetruites, int limite) {
        if (lotIds.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("select ").append(COLONNES)
                .append(" from plantation.v_plantation v where v.lot_id in (:lots)");
        if (stade != null) {
            sql.append(" and v.stade = :stade");
        } else if (sansDetruites) {
            sql.append(" and v.stade <> 'DETRUITE'");
        }
        if (q != null) {
            sql.append(" and util.sans_accent(concat_ws(' ', v.code_plantation, v.num_nat_plantation, v.nom_plantation,"
                    + " v.nom_planteur, v.num_nat_planteur, v.village)) like :q");
        }
        sql.append(" order by v.code_plantation nulls last, v.nom_plantation, v.id_plantation limit :limite");
        var requete = jdbc.sql(sql.toString()).param("lots", lotIds).param("limite", limite);
        if (stade != null) {
            requete = requete.param("stade", stade);
        }
        if (q != null) {
            requete = requete.param("q", "%" + sansAccent(q) + "%");
        }
        return requete.query((rs, n) -> lire(rs)).list();
    }

    Optional<PlantationLue> trouver(UUID id) {
        return jdbc.sql("select " + COLONNES + " from plantation.v_plantation v where v.id_plantation = :id")
                .param("id", id).query((rs, n) -> lire(rs)).optional();
    }

    /** Plantations géoréférencées des lots donnés, avec leur contour. */
    List<Carte> carte(Collection<UUID> lotIds, boolean sansDetruites) {
        if (lotIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("select " + COLONNES + """
                        , ST_AsGeoJSON(ST_ExteriorRing((select d.geom from ST_Dump(v.geom) d order by ST_Area(d.geom) desc limit 1))) as contour
                          from plantation.v_plantation v
                         where v.lot_id in (:lots) and v.geom is not null
                        """ + (sansDetruites ? " and v.stade <> 'DETRUITE'" : "") + """
                         order by v.code_plantation nulls last, v.nom_plantation, v.id_plantation
                        """)
                .param("lots", lotIds)
                .query((rs, n) -> new Carte(lire(rs), sommets(rs.getString("contour"))))
                .list();
    }

    private static PlantationLue lire(ResultSet rs) throws SQLException {
        return new PlantationLue(rs.getObject("id_plantation", UUID.class), rs.getString("num_nat_plantation"),
                rs.getString("nom_plantation"), rs.getString("code_plantation"), rs.getObject("operateur_id", UUID.class),
                rs.getString("operateur_acronyme"), rs.getString("num_nat_planteur"), rs.getString("code_planteur"),
                rs.getString("nom_planteur"), rs.getObject("lot_id", UUID.class), rs.getInt("numero_lot"),
                rs.getObject("secteur_id", UUID.class), rs.getString("ref_secteur"), rs.getObject("section_id", UUID.class),
                rs.getString("ref_section"), rs.getString("nom_section"), rs.getString("code_geo"), rs.getBoolean("georeferencee"),
                rs.getObject("superficie_ha", BigDecimal.class), rs.getString("village"), rs.getString("clone"),
                rs.getObject("annee_planting", Integer.class), rs.getObject("annee_saignee", Integer.class),
                rs.getObject("annee_destruction", Integer.class), rs.getString("stade"));
    }

    /** Sommets {@code [latitude, longitude]} d'une LineString GeoJSON ({@code [longitude, latitude]}). */
    private List<double[]> sommets(String geojson) {
        if (geojson == null) {
            return List.of();
        }
        List<double[]> sortie = new ArrayList<>();
        JsonNode positions = json.readTree(geojson).path("coordinates");
        for (JsonNode p : positions) {
            if (p.size() >= 2) {
                sortie.add(new double[] {p.get(1).asDouble(), p.get(0).asDouble()});
            }
        }
        return sortie;
    }

    private static String sansAccent(String texte) {
        return Normalizer.normalize(texte.strip(), Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }
}
