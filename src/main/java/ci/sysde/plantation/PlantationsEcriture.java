package ci.sysde.plantation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import ci.sysde.common.BusinessException;
import ci.sysde.plantation.PlantationDtos.Plantation;
import ci.sysde.plantation.PlantationDtos.PlantationDetail;
import ci.sysde.plantation.Territoire.LotInfo;
import ci.sysde.security.Acteur;
import ci.sysde.security.Perimetre;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Création, modification et suppression des plantations. Le droit {@code GERER_PLANTATION} ouvre la porte ; ensuite le lot
 * doit être dans l'étendue de l'appelant (l'administrateur : partout ; le chef secteur : ses lots). L'opérateur d'une
 * plantation est celui qui détient son lot. La suppression est logique ; une plantation encore citée par un planning ou une
 * réalisation ne se supprime pas ; une destruction n'est acceptée que sans visite à venir.
 */
@Service
class PlantationsEcriture {

    static final Set<String> TYPES_PIECE = Set.of("CNI", "CARTE_CONSULAIRE", "PASSEPORT", "EXTRAIT_NAISSANCE");
    private static final DateTimeFormatter JOUR = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /**
     * Ce qu'on enregistre. {@code numPiece} {@code null} : inchangé (modification) ; vide : effacé. {@code geoJson} ou {@code wkt} :
     * le contour ; les deux {@code null} : inchangé (modification) ou sans contour (création).
     */
    record Entree(String nom, String numNat, String code, UUID lotId, String planteurNumNat, String planteurCode,
                  String planteurNom, String planteurContact, String numPiece, String typePiece, String codeGeo,
                  String geoJson, String wkt, BigDecimal superficie, String village, String clonage, Integer anneePlanting,
                  Integer anneeSaignee, Integer anneeDestruction) {
    }

    /** L'appelant et les lots qu'il voit : calculés une fois par requête (un import écrit des milliers de lignes). */
    record Contexte(Acteur acteur, Map<UUID, LotInfo> lots, Perimetre perimetre) {
    }

    /** Ce qu'on relit avant de modifier ou supprimer (la ligne est verrouillée). */
    private record Actuelle(UUID id, UUID lotId, UUID operateurId, Integer anneeDestruction, long version) {
    }

    private final JdbcClient jdbc;
    private final Territoire territoire;
    private final PlantationService plantations;

    PlantationsEcriture(JdbcClient jdbc, Territoire territoire, PlantationService plantations) {
        this.jdbc = jdbc;
        this.territoire = territoire;
        this.plantations = plantations;
    }

    Contexte contexte(Acteur acteur) {
        return new Contexte(acteur, territoire.visibles(acteur).stream().collect(Collectors.toMap(LotInfo::id, l -> l, (a, b) -> a)),
                territoire.perimetre(acteur));
    }

    // ------------------------------------------------------------------ lecture du détail

    /** Le détail ; contact, type et numéro de pièce (masqué) seulement pour qui gère les plantations de ce lot. */
    @Transactional(readOnly = true)
    PlantationDetail detail(Acteur acteur, String id) {
        Plantation base = plantations.lire(acteur, id);
        UUID uuid = UUID.fromString(base.id());
        record Ligne(UUID lotId, BigDecimal declaree, long version, String contact, String type, String piece) {
        }
        Ligne l = jdbc.sql("""
                        select lot_id, superficie_declaree_ha, version, contact_planteur, type_piece_planteur, num_piece_planteur
                          from plantation.plantation where id_plantation = :id and supprime_le is null
                        """)
                .param("id", uuid)
                .query((rs, n) -> new Ligne(rs.getObject("lot_id", UUID.class), rs.getBigDecimal("superficie_declaree_ha"),
                        rs.getLong("version"), rs.getString("contact_planteur"), rs.getString("type_piece_planteur"),
                        rs.getString("num_piece_planteur")))
                .single();
        boolean sensible = acteur.a("GERER_PLANTATION") && peutEcrire(contexte(acteur), l.lotId());
        return new PlantationDetail(base, l.declaree(), l.version(), sensible ? l.contact() : null, sensible ? l.type() : null,
                sensible ? masque(l.piece()) : null);
    }

    private static String masque(String numero) {
        if (numero == null || numero.isBlank()) {
            return null;
        }
        return "••••" + (numero.length() > 4 ? numero.substring(numero.length() - 4) : numero);
    }

    // ------------------------------------------------------------------ création

    @Transactional
    PlantationDetail creer(Acteur acteur, Entree entree) {
        UUID id = creerDans(contexte(acteur), entree);
        return detail(acteur, id.toString());
    }

    /** Sans transaction propre : l'appelant en ouvre une (un import écrit ligne par ligne dans la sienne). */
    UUID creerDans(Contexte c, Entree brute) {
        LotInfo lot = lotEcrivable(c, brute.lotId(), false);
        Entree e = valider(brute);
        String ewkt = geometrie(e);
        verifierUnicite(lot.operateurId(), e, null);
        return jdbc.sql("""
                        insert into plantation.plantation (nom_plantation, num_nat_plantation, code_plantation, operateur_id, lot_id,
                               num_nat_planteur, code_planteur, nom_planteur, contact_planteur, num_piece_planteur, type_piece_planteur,
                               code_geo, geom, superficie_declaree_ha, village, clone, annee_planting, annee_saignee, annee_destruction)
                        values (:nom, :numNat, :code, :op, :lot, :pnn, :pc, :pn, :contact, :piece, :type, :codeGeo,
                                case when cast(:ewkt as text) is null then null else ST_GeomFromEWKT(cast(:ewkt as text)) end,
                                :sup, :village, :clone, :ap, :asg, :ad)
                        returning id_plantation
                        """)
                .param("nom", e.nom()).param("numNat", e.numNat()).param("code", e.code()).param("op", lot.operateurId())
                .param("lot", lot.id()).param("pnn", e.planteurNumNat()).param("pc", e.planteurCode()).param("pn", e.planteurNom())
                .param("contact", e.planteurContact()).param("piece", net(e.numPiece())).param("type", e.typePiece())
                .param("codeGeo", e.codeGeo()).param("ewkt", ewkt).param("sup", e.superficie()).param("village", e.village())
                .param("clone", e.clonage()).param("ap", e.anneePlanting()).param("asg", e.anneeSaignee())
                .param("ad", e.anneeDestruction())
                .query(UUID.class).single();
    }

    // ------------------------------------------------------------------ modification

    @Transactional
    PlantationDetail modifier(Acteur acteur, String id, Entree entree, Long versionAttendue) {
        modifierDans(contexte(acteur), identifiant(id), entree, versionAttendue);
        return detail(acteur, id);
    }

    void modifierDans(Contexte c, UUID id, Entree brute, Long versionAttendue) {
        Actuelle a = charger(id);
        if (!c.lots().containsKey(a.lotId())) {
            throw introuvable();
        }
        lotEcrivable(c, a.lotId(), true);
        if (versionAttendue != null && versionAttendue != a.version()) {
            throw new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DE_VERSION",
                    "La plantation a été modifiée entre-temps : rechargez-la et réessayez.");
        }
        LotInfo lot = lotEcrivable(c, brute.lotId(), false);
        if (!brute.lotId().equals(a.lotId()) && !a.operateurId().equals(lot.operateurId())) {
            throw invalide("Le nouveau lot doit être confié au même opérateur que la plantation.");
        }
        Entree e = valider(brute);
        if (e.anneeDestruction() != null && !e.anneeDestruction().equals(a.anneeDestruction())) {
            refuserSiVisitesAVenir(a.id(), e.anneeDestruction());
        }
        String ewkt = geometrie(e);
        boolean garderContour = e.geoJson() == null && e.wkt() == null;
        verifierUnicite(a.operateurId(), e, a.id());
        jdbc.sql("""
                        update plantation.plantation set
                               nom_plantation = :nom, num_nat_plantation = :numNat, code_plantation = :code, lot_id = :lot,
                               section_id = case when lot_id = :lot then section_id else null end,
                               num_nat_planteur = :pnn, code_planteur = :pc, nom_planteur = :pn, contact_planteur = :contact,
                               num_piece_planteur = case when :garderPiece then num_piece_planteur else cast(:piece as text) end,
                               type_piece_planteur = :type, code_geo = :codeGeo,
                               geom = case when :garderContour then geom else ST_GeomFromEWKT(cast(:ewkt as text)) end,
                               superficie_declaree_ha = :sup, village = :village, clone = :clone, annee_planting = :ap,
                               annee_saignee = :asg, annee_destruction = :ad, version = version + 1
                         where id_plantation = :id and supprime_le is null
                        """)
                .param("nom", e.nom()).param("numNat", e.numNat()).param("code", e.code()).param("lot", lot.id())
                .param("pnn", e.planteurNumNat()).param("pc", e.planteurCode()).param("pn", e.planteurNom())
                .param("contact", e.planteurContact()).param("garderPiece", e.numPiece() == null).param("piece", net(e.numPiece()))
                .param("type", e.typePiece()).param("codeGeo", e.codeGeo()).param("garderContour", garderContour)
                .param("ewkt", ewkt).param("sup", e.superficie()).param("village", e.village()).param("clone", e.clonage())
                .param("ap", e.anneePlanting()).param("asg", e.anneeSaignee()).param("ad", e.anneeDestruction())
                .param("id", a.id()).update();
    }

    // ------------------------------------------------------------------ suppression

    /** Suppression logique ; refusée tant qu'un planning ou une réalisation cite la plantation. */
    @Transactional
    void supprimer(Acteur acteur, String id) {
        Contexte c = contexte(acteur);
        Actuelle a = charger(identifiant(id));
        if (!c.lots().containsKey(a.lotId())) {
            throw introuvable();
        }
        lotEcrivable(c, a.lotId(), true);
        long lignes = jdbc.sql("select count(*) from planning.ligne_planning where plantation_id = :id and supprime_le is null")
                .param("id", a.id()).query(Long.class).single();
        long realisations = jdbc.sql("select count(*) from planning.realisation where plantation_id = :id and supprime_le is null")
                .param("id", a.id()).query(Long.class).single();
        if (lignes + realisations > 0) {
            throw new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES", "Cette plantation est citée par " + lignes
                    + " ligne(s) de planning et " + realisations + " réalisation(s) : elle ne peut pas être supprimée. "
                    + "Si elle n'existe plus, enregistrez son année de destruction.");
        }
        jdbc.sql("update plantation.plantation set supprime_le = now(), version = version + 1 where id_plantation = :id and supprime_le is null")
                .param("id", a.id()).update();
    }

    // ------------------------------------------------------------------ règles

    /**
     * Le lot doit exister dans l'étendue de l'appelant et être confié à un opérateur. {@code existante} : la plantation y est déjà
     * (un lot hors étendue y est alors un refus d'accès, pas un lot inconnu).
     */
    private LotInfo lotEcrivable(Contexte c, UUID lotId, boolean existante) {
        LotInfo lot = c.lots().get(lotId);
        if (lot == null) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", "Ce lot n'est pas dans votre périmètre.");
        }
        if (lot.operateurId() == null) {
            throw invalide("Ce lot n'est confié à aucun opérateur : on ne peut pas y enregistrer de plantation.");
        }
        if (!c.perimetre().voitLot(lot.operateurId(), lot.secteurId(), lot.id())) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE",
                    existante ? "Vous ne pouvez pas modifier une plantation de ce lot." : "Ce lot n'est pas dans votre périmètre.");
        }
        return lot;
    }

    private boolean peutEcrire(Contexte c, UUID lotId) {
        LotInfo lot = c.lots().get(lotId);
        return lot != null && lot.operateurId() != null && c.perimetre().voitLot(lot.operateurId(), lot.secteurId(), lot.id());
    }

    /** Normalise les textes et contrôle les règles lisibles (années, type de pièce) avant que la base ne les refuse. */
    private Entree valider(Entree e) {
        if (net(e.nom()) == null) {
            throw invalide("Le nom de la plantation est obligatoire.");
        }
        String type = net(e.typePiece());
        if (type != null && !TYPES_PIECE.contains(type)) {
            throw invalide("Type de pièce inconnu : « " + type + " » (CNI, CARTE_CONSULAIRE, PASSEPORT ou EXTRAIT_NAISSANCE).");
        }
        int limite = LocalDate.now().getYear() + 1;
        for (Integer annee : new Integer[] {e.anneePlanting(), e.anneeSaignee(), e.anneeDestruction()}) {
            if (annee != null && (annee < 1900 || annee > limite)) {
                throw invalide("Une année de plantation, de saignée ou de destruction doit être comprise entre 1900 et " + limite + ".");
            }
        }
        if (e.anneePlanting() != null && e.anneeSaignee() != null && e.anneeSaignee() < e.anneePlanting()) {
            throw invalide("L'année de saignée doit être postérieure à l'année de plantation.");
        }
        if (e.anneeDestruction() != null && e.anneePlanting() != null && e.anneeDestruction() < e.anneePlanting()) {
            throw invalide("L'année de destruction doit être postérieure à l'année de plantation.");
        }
        if (e.anneeDestruction() != null && e.anneeSaignee() != null && e.anneeDestruction() < e.anneeSaignee()) {
            throw invalide("L'année de destruction doit être postérieure à l'année de saignée.");
        }
        if (e.superficie() != null && e.superficie().signum() < 0) {
            throw invalide("La superficie ne peut pas être négative.");
        }
        return new Entree(net(e.nom()), net(e.numNat()), net(e.code()), e.lotId(), net(e.planteurNumNat()), net(e.planteurCode()),
                net(e.planteurNom()), net(e.planteurContact()), e.numPiece() == null ? null : e.numPiece().strip(), type,
                net(e.codeGeo()), e.geoJson(), e.wkt(), e.superficie(), net(e.village()), net(e.clonage()), e.anneePlanting(),
                e.anneeSaignee(), e.anneeDestruction());
    }

    /**
     * Le contour sous la forme que la base reçoit (EWKT, MultiPolygon, WGS 84), ou {@code null} sans contour. Refuse un contour
     * illisible, qui n'est pas un polygone, hors des limites du globe ou invalide (par exemple qui se croise).
     */
    private String geometrie(Entree e) {
        boolean json = e.geoJson() != null;
        if (!json && e.wkt() == null) {
            return null;
        }
        String source = json ? "ST_SetSRID(ST_GeomFromGeoJSON(cast(:g as text)), 4326)" : "ST_SetSRID(ST_GeomFromText(cast(:g as text)), 4326)";
        record Lue(boolean valide, String raison, String type, double xMin, double xMax, double yMin, double yMax, String ewkt) {
        }
        Lue l;
        try {
            l = jdbc.sql("select ST_IsValid(g) as valide, ST_IsValidReason(g) as raison, GeometryType(g) as type, ST_XMin(g) as x0, "
                            + "ST_XMax(g) as x1, ST_YMin(g) as y0, ST_YMax(g) as y1, ST_AsEWKT(ST_Multi(g)) as ewkt from (select " + source + " as g) t")
                    .param("g", json ? e.geoJson() : e.wkt())
                    .query((rs, n) -> new Lue(rs.getBoolean("valide"), rs.getString("raison"), rs.getString("type"), rs.getDouble("x0"),
                            rs.getDouble("x1"), rs.getDouble("y0"), rs.getDouble("y1"), rs.getString("ewkt")))
                    .single();
        } catch (DataAccessException illisible) {
            throw invalide("Contour illisible : un polygone en " + (json ? "GeoJSON" : "WKT") + " est attendu.");
        }
        if (l.type() == null || !(l.type().equals("POLYGON") || l.type().equals("MULTIPOLYGON"))) {
            throw invalide("Le contour doit être un polygone ou un multi-polygone.");
        }
        if (!l.valide()) {
            throw invalide("Contour invalide : " + l.raison() + ".");
        }
        if (l.xMin() < -180 || l.xMax() > 180 || l.yMin() < -90 || l.yMax() > 90) {
            throw invalide("Le contour doit être en WGS 84 (longitude, latitude en degrés).");
        }
        return l.ewkt();
    }

    private void verifierUnicite(UUID operateurId, Entree e, UUID sauf) {
        UUID exclu = sauf == null ? new UUID(0, 0) : sauf;
        if (e.code() != null && existe("operateur_id = :o and code_plantation = :v", operateurId, e.code(), exclu)) {
            throw conflit("Le code « " + e.code() + " » existe déjà chez cet opérateur.");
        }
        if (e.numNat() != null && existe("num_nat_plantation = :v", operateurId, e.numNat(), exclu)) {
            throw conflit("Le numéro national « " + e.numNat() + " » est déjà attribué à une autre plantation.");
        }
        if (e.codeGeo() != null && existe("code_geo = :v", operateurId, e.codeGeo(), exclu)) {
            throw conflit("Le code de géoréférencement « " + e.codeGeo() + " » est déjà attribué à une autre plantation.");
        }
    }

    private boolean existe(String condition, UUID operateurId, String valeur, UUID exclu) {
        return jdbc.sql("select count(*) from plantation.plantation where supprime_le is null and id_plantation <> :x and " + condition)
                .param("o", operateurId).param("v", valeur).param("x", exclu).query(Long.class).single() > 0;
    }

    /**
     * Une destruction à partir d'une année est refusée tant que des visites de cette année ou des suivantes, pas encore réalisées,
     * citent la plantation : retirées du planning (ou remplacées), elles ne disparaîtront plus en silence d'une tablette.
     */
    private void refuserSiVisitesAVenir(UUID id, int annee) {
        record Visite(LocalDate date, String activite, String matricule, long total) {
        }
        List<Visite> visites = jdbc.sql("""
                        select l.date_debut, a.libelle, c.matricule, count(*) over () as total
                          from planning.ligne_planning l
                          join planning.plan_annuel p on p.id = l.plan_id and p.supprime_le is null
                          join planning.activite a on a.id = l.activite_id
                          join iam.compte c on c.id = p.compte_id
                         where l.plantation_id = :id and l.supprime_le is null and l.date_debut >= make_date(:annee, 1, 1)
                           and not exists (select 1 from planning.realisation r where r.ligne_id = l.id and r.supprime_le is null)
                         order by l.date_debut, l.id
                         limit 5
                        """)
                .param("id", id).param("annee", annee)
                .query((rs, n) -> new Visite(rs.getObject("date_debut", LocalDate.class), rs.getString("libelle"),
                        rs.getString("matricule"), rs.getLong("total")))
                .list();
        if (visites.isEmpty()) {
            return;
        }
        List<String> lignes = new ArrayList<>();
        for (Visite v : visites) {
            lignes.add(v.date().format(JOUR) + " : " + v.activite() + " (" + v.matricule() + ")");
        }
        long total = visites.get(0).total();
        throw new BusinessException(HttpStatus.CONFLICT, "VISITES_PLANIFIEES",
                "Destruction impossible pour le moment : cette plantation a encore " + total + " visite(s) planifiée(s) à partir de "
                        + annee + ". Retirez-les ou remplacez-les d'abord. " + String.join(" ; ", lignes)
                        + (total > visites.size() ? " ; …" : "") + ".");
    }

    private Actuelle charger(UUID id) {
        return jdbc.sql("""
                        select id_plantation, lot_id, operateur_id, annee_destruction, version
                          from plantation.plantation where id_plantation = :id and supprime_le is null for update
                        """)
                .param("id", id)
                .query((rs, n) -> new Actuelle(rs.getObject("id_plantation", UUID.class), rs.getObject("lot_id", UUID.class),
                        rs.getObject("operateur_id", UUID.class), rs.getObject("annee_destruction", Integer.class), rs.getLong("version")))
                .optional().orElseThrow(PlantationsEcriture::introuvable);
    }

    static UUID identifiant(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw introuvable();
        }
    }

    private static String net(String texte) {
        return texte == null || texte.isBlank() ? null : texte.strip();
    }

    private static BusinessException introuvable() {
        return new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Plantation introuvable.");
    }

    private static BusinessException invalide(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", message);
    }

    private static BusinessException conflit(String message) {
        return new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES", message);
    }
}
