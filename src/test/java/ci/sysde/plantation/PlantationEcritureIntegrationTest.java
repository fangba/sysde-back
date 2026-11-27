package ci.sysde.plantation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/** Création, modification et suppression des plantations : droit, périmètre, règles, version, audit. */
class PlantationEcritureIntegrationTest extends AbstractIntegrationTest {

    private static final Map<String, Object> CARRE = Map.of("type", "Polygon", "coordinates",
            List.of(List.of(List.of(-4.00, 5.30), List.of(-3.99, 5.30), List.of(-3.99, 5.31), List.of(-4.00, 5.31), List.of(-4.00, 5.30))));
    private static final Map<String, Object> NOEUD_PAPILLON = Map.of("type", "Polygon", "coordinates",
            List.of(List.of(List.of(-4.0, 5.0), List.of(-3.999, 5.001), List.of(-3.999, 5.0), List.of(-4.0, 5.001), List.of(-4.0, 5.0))));

    private Secteur a() {
        return secteur("PE", "02");
    }

    private Map<String, Object> corps(Secteur s, int lot, String code) {
        var m = new HashMap<String, Object>();
        m.put("name", "Plantation " + code);
        m.put("code", code);
        m.put("nationalNumber", "NN-" + code);
        m.put("lotId", s.equipe().lots().get(lot).toString());
        m.put("planterName", "Planteur " + code);
        m.put("planterNationalNumber", "PL-" + code);
        m.put("planterContact", "0700000000");
        m.put("idCardType", "CNI");
        m.put("idCardNumber", "CI12345678");
        m.put("village", "Village");
        m.put("clone", "PB260");
        m.put("declaredHectares", 12.5);
        m.put("plantedYear", 2012);
        m.put("tappingYear", 2019);
        return m;
    }

    private ResponseEntity<Map<String, Object>> poster(RestClient c, Map<String, Object> corps) {
        return c.post().uri("/plantations").contentType(MediaType.APPLICATION_JSON).body(corps).retrieve().toEntity(OBJET);
    }

    private ResponseEntity<Map<String, Object>> modifier(RestClient c, String id, Map<String, Object> corps) {
        return c.put().uri("/plantations/" + id).contentType(MediaType.APPLICATION_JSON).body(corps).retrieve().toEntity(OBJET);
    }

    private String creer(RestClient c, Map<String, Object> corps) {
        var r = poster(c, corps);
        assertThat(statut(r)).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map<String, Object>> lire(RestClient c, String id) {
        return c.get().uri("/plantations/" + id).retrieve().toEntity(OBJET);
    }

    @Test
    void leChefSecteurCreeUnePlantationDansSonLotEtLeDetailMasqueLaPiece() {
        Secteur s = a();
        var r = poster(s.cs(), corps(s, 0, "C-" + UUID.randomUUID().toString().substring(0, 6)));
        assertThat(statut(r)).isEqualTo(HttpStatus.CREATED);
        var d = r.getBody();
        assertThat(d).containsEntry("stage", "SAIGNEE").containsEntry("geolocated", false).containsEntry("plantedYear", 2012)
                .containsEntry("planterContact", "0700000000").containsEntry("idCardType", "CNI")
                .containsEntry("idCardNumberMasked", "••••5678").containsEntry("version", 0);
        assertThat(d.toString()).doesNotContain("CI12345678");
        // l'opérateur est celui qui détient le lot ; la liste ne montre ni contact ni pièce
        assertThat(d).containsEntry("operator", "PL02");
        var liste = s.cs().get().uri("/plantations?q=" + d.get("code")).retrieve().toEntity(LISTE).getBody();
        assertThat(liste).hasSize(1);
        assertThat(liste.get(0)).doesNotContainKeys("planterContact", "idCardNumberMasked", "idCardType");
        assertThat(liste.get(0).toString()).doesNotContain("0700000000").doesNotContain("5678");
        // un moniteur du secteur lit le détail sans les champs sensibles
        var moniteur = lire(s.moC(), (String) d.get("id")).getBody();
        assertThat(moniteur).containsEntry("code", d.get("code")).doesNotContainKeys("planterContact", "idCardNumberMasked", "idCardType");
    }

    @Test
    void ilFautLeDroitEtLeLotDoitEtreDansLePerimetre() {
        Secteur s = a();
        Secteur autre = secteur("PG", "04");
        String code = "P-" + UUID.randomUUID().toString().substring(0, 6);
        // un moniteur n'a pas GERER_PLANTATION
        assertThat(statut(poster(s.moC(), corps(s, 0, code)))).isEqualTo(HttpStatus.FORBIDDEN);
        // un chef secteur n'écrit pas dans le secteur d'un autre opérateur
        var chezLAutre = corps(s, 0, code);
        chezLAutre.put("lotId", autre.equipe().lots().get(0).toString());
        assertThat(statut(poster(s.cs(), chezLAutre))).isEqualTo(HttpStatus.FORBIDDEN);
        // un lot inconnu : refusé aussi
        var inconnu = corps(s, 0, code);
        inconnu.put("lotId", UUID.randomUUID().toString());
        assertThat(statut(poster(s.cs(), inconnu))).isEqualTo(HttpStatus.FORBIDDEN);
        // l'administrateur écrit partout
        assertThat(statut(poster(admin(), chezLAutre))).isEqualTo(HttpStatus.CREATED);
        // sans le détail sensible pour qui n'a pas le droit sur ce lot : le chef secteur de a lit, mais pas la pièce d'une plantation d'ailleurs
        String id = creer(admin(), corps(autre, 1, "X-" + UUID.randomUUID().toString().substring(0, 6)));
        assertThat(lire(autre.cs(), id).getBody()).containsKey("idCardNumberMasked");
        assertThat(statut(lire(s.cs(), id))).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void lesDoublonsEtLesValeursIncoherentesSontRefuses() {
        Secteur s = a();
        String code = "D-" + UUID.randomUUID().toString().substring(0, 6);
        creer(s.cs(), corps(s, 0, code));
        // même code chez le même opérateur, même numéro national, même code de géoréférencement
        var memeCode = corps(s, 1, code);
        memeCode.put("nationalNumber", "AUTRE-" + code);
        var r = poster(s.cs(), memeCode);
        assertThat(statut(r)).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) r.getBody().get("message")).contains("existe déjà chez cet opérateur");
        var memeNumero = corps(s, 1, "Z-" + code);
        memeNumero.put("nationalNumber", "NN-" + code);
        assertThat((String) poster(s.cs(), memeNumero).getBody().get("message")).contains("numéro national");
        var geo = corps(s, 0, "G1-" + code);
        geo.put("geoCode", "GEO-" + code);
        creer(s.cs(), geo);
        var memeGeo = corps(s, 0, "G2-" + code);
        memeGeo.put("geoCode", "GEO-" + code);
        assertThat((String) poster(s.cs(), memeGeo).getBody().get("message")).contains("géoréférencement");

        var sansNom = corps(s, 0, "N-" + code);
        sansNom.put("name", " ");
        assertThat(statut(poster(s.cs(), sansNom))).isEqualTo(HttpStatus.BAD_REQUEST);
        var annees = corps(s, 0, "A-" + code);
        annees.put("plantedYear", 2015);
        annees.put("tappingYear", 2010);
        assertThat((String) poster(s.cs(), annees).getBody().get("message")).contains("saignée");
        var piece = corps(s, 0, "T-" + code);
        piece.put("idCardType", "PERMIS");
        assertThat((String) poster(s.cs(), piece).getBody().get("message")).contains("Type de pièce inconnu");
        var futur = corps(s, 0, "F-" + code);
        futur.put("plantedYear", ANNEE + 5);
        assertThat(statut(poster(s.cs(), futur))).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void leContourEstValideEtDonneLaSuperficie() {
        Secteur s = a();
        String code = "K-" + UUID.randomUUID().toString().substring(0, 6);
        var croise = corps(s, 0, code);
        croise.put("geometry", NOEUD_PAPILLON);
        var refus = poster(s.cs(), croise);
        assertThat(statut(refus)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) refus.getBody().get("message")).contains("Contour invalide");
        var point = corps(s, 0, code);
        point.put("geometry", Map.of("type", "Point", "coordinates", List.of(-4.0, 5.3)));
        assertThat((String) poster(s.cs(), point).getBody().get("message")).contains("polygone");
        var hors = corps(s, 0, code);
        hors.put("geometry", Map.of("type", "Polygon", "coordinates",
                List.of(List.of(List.of(500.0, 5.0), List.of(500.1, 5.0), List.of(500.1, 5.1), List.of(500.0, 5.0)))));
        assertThat((String) poster(s.cs(), hors).getBody().get("message")).contains("WGS 84");

        var ok = corps(s, 0, code);
        ok.put("geometry", CARRE);
        var d = poster(s.cs(), ok).getBody();
        assertThat(d).containsEntry("geolocated", true);
        assertThat(((Number) d.get("hectares")).doubleValue()).isBetween(100.0, 2000.0);      // un carré de 0,01° ≈ 1 200 ha
        assertThat(((Number) d.get("declaredHectares")).doubleValue()).isEqualTo(12.5);
    }

    @Test
    void laModificationGardeLaPieceEtLeContourAbsentsEtDetecteLesConflits() {
        Secteur s = a();
        String code = "M-" + UUID.randomUUID().toString().substring(0, 6);
        var avec = corps(s, 0, code);
        avec.put("geometry", CARRE);
        String id = creer(s.cs(), avec);

        var change = corps(s, 0, code);
        change.remove("idCardNumber");                       // absent : la pièce est gardée
        change.put("name", "Nouveau nom");
        change.put("village", "Autre village");
        var r = modifier(s.cs(), id, change);
        assertThat(statut(r)).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("name", "Nouveau nom").containsEntry("village", "Autre village")
                .containsEntry("idCardNumberMasked", "••••5678").containsEntry("geolocated", true).containsEntry("version", 1);

        // version périmée : 409 ; version à jour : acceptée
        var perimee = corps(s, 0, code);
        perimee.put("expectedVersion", 0);
        var conflit = modifier(s.cs(), id, perimee);
        assertThat(statut(conflit)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflit.getBody()).containsEntry("code", "CONFLIT_DE_VERSION");
        var courante = corps(s, 0, code);
        courante.put("expectedVersion", 1);
        courante.put("idCardNumber", "");                    // vide : la pièce est effacée
        var efface = modifier(s.cs(), id, courante);
        assertThat(statut(efface)).isEqualTo(HttpStatus.OK);
        assertThat(efface.getBody()).doesNotContainKey("idCardNumberMasked").containsEntry("version", 2);

        // le moniteur ne modifie pas ; une plantation inconnue : 404
        assertThat(statut(modifier(s.moC(), id, corps(s, 0, code)))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(statut(modifier(s.cs(), UUID.randomUUID().toString(), corps(s, 0, code)))).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void changerDeLotRetireLaSectionEtLeNouveauLotResteChezLeMemeOperateur() {
        Secteur s = a();
        Secteur autre = secteur("PG", "04");
        String code = "L-" + UUID.randomUUID().toString().substring(0, 6);
        String id = creer(s.cs(), corps(s, 0, code));
        assertThat(statut(s.cs().put().uri("/plantations/" + id + "/section").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("sectionId", s.section().toString())).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.OK);
        var autreLot = modifier(s.cs(), id, corps(s, 1, code));
        assertThat(statut(autreLot)).isEqualTo(HttpStatus.OK);
        assertThat(autreLot.getBody()).containsEntry("lot", jdbc.sql("select numero from referentiel.lot where id = :l")
                .param("l", s.equipe().lots().get(1)).query(Integer.class).single()).doesNotContainKey("sectionId");
        // vers un lot d'un autre opérateur : le chef secteur n'y est pas chez lui (403), l'administrateur voit le motif (400)
        var versAutre = corps(s, 0, code);
        versAutre.put("lotId", autre.equipe().lots().get(0).toString());
        assertThat(statut(modifier(s.cs(), id, versAutre))).isEqualTo(HttpStatus.FORBIDDEN);
        var admin = modifier(admin(), id, versAutre);
        assertThat(statut(admin)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) admin.getBody().get("message")).contains("même opérateur");
    }

    @Test
    void uneDestructionEstRefuseeTantQueDesVisitesSontPlanifiees() {
        Secteur s = a();
        String code = "V-" + UUID.randomUUID().toString().substring(0, 6);
        String id = creer(s.cs(), corps(s, 0, code));
        assertThat(statut(put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne("VISITE_PLANTATION", 4, 8, s, true, id)))))
                .isEqualTo(HttpStatus.OK);

        var detruite = corps(s, 0, code);
        detruite.put("destroyedYear", ANNEE);
        var refus = modifier(s.cs(), id, detruite);
        assertThat(statut(refus)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refus.getBody()).containsEntry("code", "VISITES_PLANIFIEES");
        assertThat((String) refus.getBody().get("message")).contains("1 visite(s)").contains("08/04/" + ANNEE);
        // une plantation citée par un planning ne se supprime pas non plus
        assertThat(statut(s.cs().delete().uri("/plantations/" + id).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.CONFLICT);

        // la visite retirée du planning : la destruction passe, et la plantation reste listée comme détruite
        assertThat(statut(put(s.moC(), "/plannings/mon-planning/lignes", List.of()))).isEqualTo(HttpStatus.OK);
        var ok = modifier(s.cs(), id, detruite);
        assertThat(statut(ok)).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("stage", "DETRUITE").containsEntry("destroyedYear", ANNEE);
        assertThat(s.cs().get().uri("/plantations?stage=DETRUITE&q=" + code).retrieve().toEntity(LISTE).getBody()).hasSize(1);
        // et plus aucune visite ne peut la choisir
        assertThat(statut(put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne("VISITE_PLANTATION", 4, 8, s, true, id)))))
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void laSuppressionEstLogiqueEtLAuditNeGardeNiLaPieceNiLeContact() {
        Secteur s = a();
        String code = "S-" + UUID.randomUUID().toString().substring(0, 6);
        String id = creer(s.cs(), corps(s, 0, code));
        assertThat(statut(s.moC().delete().uri("/plantations/" + id).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(statut(s.cs().delete().uri("/plantations/" + id).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statut(lire(s.cs(), id))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(s.cs().get().uri("/plantations?q=" + code).retrieve().toEntity(LISTE).getBody()).isEmpty();
        assertThat(jdbc.sql("select supprime_le is not null from plantation.plantation where id_plantation = cast(:id as uuid)")
                .param("id", id).query(Boolean.class).single()).isTrue();
        assertThat(statut(s.cs().delete().uri("/plantations/" + id).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.NOT_FOUND);
        // l'audit a tracé la création et la suppression, sans la pièce ni le contact
        assertThat(jdbc.sql("select count(*) from audit.evenement where schema_nom = 'plantation' and objet_id = :id")
                .param("id", id).query(Long.class).single()).isGreaterThanOrEqualTo(2L);
        assertThat(jdbc.sql("""
                        select count(*) from audit.evenement where schema_nom = 'plantation' and objet_id = :id
                           and (nouvelles::text like '%CI12345678%' or anciennes::text like '%CI12345678%'
                                or nouvelles::text like '%0700000000%' or anciennes::text like '%0700000000%')
                        """).param("id", id).query(Long.class).single()).isZero();
    }
}
