package ci.sysde.plantation;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import ci.sysde.common.BusinessException;
import ci.sysde.plantation.PlantationDtos.Plantation;
import ci.sysde.plantation.Territoire.LotInfo;
import ci.sysde.security.Acteur;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Les plantations de SysDE, filtrées par le territoire que l'appelant voit. Seul le chef secteur affecte une plantation
 * à une section ({@code plantation.section_id}, la section doit être du lot de la plantation).
 */
@Service
class PlantationService {

    static final int MAX = 20_000;
    private static final Set<String> STADES = Set.of("JEUNE", "SAIGNEE", PlantationLue.DETRUITE);

    /** Une plantation et son lot SysDE (titulaire, secteur). */
    record Vue(PlantationLue p, LotInfo lot) {
    }

    private final PlantationRepository plantations;
    private final Territoire territoire;
    private final JdbcClient jdbc;

    PlantationService(PlantationRepository plantations, Territoire territoire, JdbcClient jdbc) {
        this.plantations = plantations;
        this.territoire = territoire;
        this.jdbc = jdbc;
    }

    /** {@code stade} : JEUNE, SAIGNEE ou DETRUITE ; absent, toutes les plantations (détruites comprises). */
    @Transactional(readOnly = true)
    List<Plantation> lister(Acteur acteur, String q, Integer lot, UUID secteurId, String stade) {
        if (stade != null && !STADES.contains(stade)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Stade inconnu : JEUNE, SAIGNEE ou DETRUITE.");
        }
        Map<UUID, LotInfo> lots = parId(lotsVisibles(acteur, secteurId, null, lot));
        String filtre = q == null || q.isBlank() ? null : q;
        List<PlantationLue> lues = plantations.lister(lots.keySet(), filtre, stade, false, MAX + 1);
        if (lues.size() > MAX) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                    "Trop de plantations (plus de " + MAX + ") : filtrez par secteur, lot ou recherche.");
        }
        return lues.stream().map(p -> dto(new Vue(p, lots.get(p.lotId())))).toList();
    }

    /** Les lots que l'appelant voit, affinés par secteur, titulaire du lot et numéro de lot. */
    List<LotInfo> lotsVisibles(Acteur acteur, UUID secteurId, UUID operateurId, Integer lot) {
        return territoire.visibles(acteur).stream()
                .filter(l -> secteurId == null || l.secteurId().equals(secteurId))
                .filter(l -> operateurId == null || operateurId.equals(l.operateurId()))
                .filter(l -> lot == null || l.numero() == lot)
                .toList();
    }

    /** Une plantation par son identifiant, dans le territoire visible ; 404 sinon. */
    @Transactional(readOnly = true)
    Plantation lire(Acteur acteur, String id) {
        return dto(visible(acteur, id));
    }

    /** {@code PUT /plantations/{id}/section} : le chef secteur affecte la plantation à une section de son lot ; {@code null} retire. */
    @Transactional
    Plantation affecter(Acteur acteur, String id, UUID sectionId) {
        if (!acteur.estProfil(Acteur.CHEF_SECTEUR)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", "Seul le chef secteur affecte les plantations aux sections.");
        }
        Vue v = visible(acteur, id);
        LotInfo lot = v.lot();
        if (lot.operateurId() == null || !territoire.perimetre(acteur).voitLot(lot.operateurId(), lot.secteurId(), lot.id())) {
            throw introuvable();
        }
        if (sectionId != null) {
            UUID lotDeLaSection = jdbc.sql("select lot_id from referentiel.section where id = :id and supprime_le is null")
                    .param("id", sectionId).query(UUID.class).optional()
                    .orElseThrow(() -> new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Section inconnue."));
            if (!lotDeLaSection.equals(lot.id())) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                        "La section doit appartenir au lot de la plantation (lot " + lot.numero() + ").");
            }
        }
        if (!java.util.Objects.equals(v.p().sectionId(), sectionId)) {
            jdbc.sql("update plantation.plantation set section_id = :s where id_plantation = :id")
                    .param("s", sectionId).param("id", v.p().id()).update();
        }
        return dto(visible(acteur, id));
    }

    /** La plantation et son lot, si le lot est visible de l'appelant ; 404 sinon. */
    private Vue visible(Acteur acteur, String id) {
        UUID uuid = identifiant(id);
        PlantationLue p = plantations.trouver(uuid).orElseThrow(PlantationService::introuvable);
        LotInfo lot = parId(territoire.visibles(acteur)).get(p.lotId());
        if (lot == null) {
            throw introuvable();
        }
        return new Vue(p, lot);
    }

    private static Map<UUID, LotInfo> parId(List<LotInfo> lots) {
        return lots.stream().collect(Collectors.toMap(LotInfo::id, l -> l, (a, b) -> a));
    }

    /** Un identifiant qui n'est pas un UUID ne peut être celui d'aucune plantation : 404. */
    private static UUID identifiant(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw introuvable();
        }
    }

    static Plantation dto(Vue v) {
        PlantationLue p = v.p();
        LotInfo l = v.lot();
        return new Plantation(p.id().toString(), p.code() != null ? p.code() : p.nom(), p.nom(), p.numNat(),
                p.planteurNom() == null ? "" : p.planteurNom(), p.planteurNumNat(), p.planteurCode(), p.village(),
                l.operateurId(), l.operateur(), l.secteurId(), l.secteurCode(), l.secteurNom(), l.numero(),
                p.sectionNom() == null ? "" : p.sectionNom(), p.sectionId(), p.sectionNom(),
                p.superficieHa() == null ? BigDecimal.ZERO : p.superficieHa(), p.anneePlanting(), p.anneeSaignee(),
                p.anneeDestruction(), p.clonage(), p.stade(), p.georeferencee(), p.codeGeo());
    }

    private static BusinessException introuvable() {
        return new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Plantation introuvable.");
    }
}
