package ci.sysde.planning;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.notification.NotificationService;
import ci.sysde.planning.PlanningDtos.AnnualPlan;
import ci.sysde.planning.PlanningDtos.Frequency;
import ci.sysde.planning.PlanningDtos.Invitee;
import ci.sysde.planning.PlanningDtos.FrequencyCheck;
import ci.sysde.planning.PlanningDtos.PersonRef;
import ci.sysde.planning.PlanningDtos.PlanActivity;
import ci.sysde.planning.PlanningDtos.PlanLine;
import ci.sysde.planning.PlanningDtos.PlanLineInput;
import ci.sysde.planning.PlanningDtos.Rejection;
import ci.sysde.planning.PlanningDtos.Submission;
import ci.sysde.plantation.PlantationsDuPlanning;
import ci.sysde.security.Acteur;
import ci.sysde.security.Perimetre;
import ci.sysde.security.PerimetreService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Planning annuel d'activités. La base porte les règles d'intégrité d'une ligne (année du plan, activité propre au profil,
 * planifiable, visite d'un jour) et du rejet (motif). Ici : le cycle de vie du plan (brouillon, soumis, validé), le
 * verrouillage des activités soumises, qui peut agir sur quel plan (titulaire, secrétaire, chef secteur) et les notifications.
 *
 * <p>Pas encore contrôlé : les fréquences (nombre de séances par période, par plantation…) : les règles sont des données
 * ({@code activite_profil}), mais qui les vérifie reste à décider avec le client.
 */
@Service
public class PlanningService {

    static final Set<String> PROFILS_PLANNING = Set.of("CS", "CF", "CO", "FS", "MO", "ES");
    private static final List<String> EQUIPE_DU_CS = List.of("CF", "CO", "FS", "MO", "ES");
    private static final List<String> EQUIPE_DE_LA_SECRETAIRE = List.of("CS", "CF", "CO", "FS", "MO", "ES");

    private record PlanRow(UUID id, UUID compteId, int annee, String statut, OffsetDateTime rejetLe, String rejetMotif,
                           String saisiPar, OffsetDateTime saisiLe) {
    }

    private record ActiviteInfo(UUID id, String libelle, String categorie, boolean actif, boolean planifiee) {
    }

    private final JdbcClient jdbc;
    private final PerimetreService perimetres;
    private final NotificationService notifications;
    private final PlantationsDuPlanning plantations;

    /** AVERTIR : les fréquences se contrôlent à la demande, sans bloquer ; BLOQUER : une soumission non conforme est refusée (422). */
    private final boolean bloquerSurFrequences;

    PlanningService(JdbcClient jdbc, PerimetreService perimetres, NotificationService notifications,
                    PlantationsDuPlanning plantations,
                    @org.springframework.beans.factory.annotation.Value("${sysde.planning.controle-frequences:AVERTIR}") String controleFrequences) {
        this.bloquerSurFrequences = "BLOQUER".equalsIgnoreCase(controleFrequences);
        this.plantations = plantations;
        this.jdbc = jdbc;
        this.perimetres = perimetres;
        this.notifications = notifications;
    }

    // ------------------------------------------------------------------ référentiel

    /** Activités que le profil de l'appelant peut planifier, avec leurs fréquences (lecture seule). */
    @Transactional(readOnly = true)
    public List<PlanActivity> activites(Acteur acteur) {
        return activitesDuProfil(acteur.profil(), true);
    }

    /**
     * Activités que le profil de l'appelant peut <b>réaliser</b> : les planifiables et celles qui se font sur le terrain
     * sans ligne de planning (découverte du verger). Sert l'amorçage du mobile, qui en déduit les rubriques proposées à
     * chaque poste ; les écrans de planning du web gardent {@link #activites}.
     */
    @Transactional(readOnly = true)
    public List<PlanActivity> activitesRealisables(Acteur acteur) {
        return activitesDuProfil(acteur.profil(), false);
    }

    private List<PlanActivity> activitesDuProfil(String profil, boolean planifiablesSeulement) {
        Map<UUID, PlanActivity> par = new LinkedHashMap<>();
        Map<UUID, List<Frequency>> frequences = new HashMap<>();
        jdbc.sql("""
                        select a.id, a.code, a.libelle, a.categorie, a.duree_jours, a.planifiee, a.mois_debut, a.mois_fin,
                               ap.nombre, ap.periode, ap.par, ap.superficie_min_ha, ap.superficie_max_ha, ap.regle
                          from planning.activite a
                          join planning.activite_profil ap on ap.activite_id = a.id and ap.profil = :profil and ap.supprime_le is null
                         where a.supprime_le is null and a.actif and (a.planifiee or not :planifiables)
                         order by a.ordre, ap.superficie_min_ha nulls first
                        """)
                .param("profil", profil).param("planifiables", planifiablesSeulement)
                .query((rs, n) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    frequences.computeIfAbsent(id, k -> new ArrayList<>()).add(new Frequency(rs.getObject("nombre", Integer.class),
                            rs.getString("periode"), rs.getString("par"), rs.getBigDecimal("superficie_min_ha"),
                            rs.getBigDecimal("superficie_max_ha"), rs.getString("regle")));
                    par.computeIfAbsent(id, k -> {
                        try {
                            return new PlanActivity(id, rs.getString("code"), rs.getString("libelle"), rs.getString("categorie"),
                                    rs.getInt("duree_jours"), rs.getBoolean("planifiee"), rs.getObject("mois_debut", Integer.class),
                                    rs.getObject("mois_fin", Integer.class), frequences.get(id));
                        } catch (java.sql.SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    });
                    return id;
                }).list();
        return List.copyOf(par.values());
    }

    // ------------------------------------------------------------------ contrôle des fréquences

    /** Contrôle des dates de mon planning face aux fréquences de mon profil (informatif : rien n'est bloqué). */
    @Transactional
    List<FrequencyCheck> controlerMonPlanning(Acteur acteur, int annee) {
        exigerProfilPlanning(acteur);
        return controler(obtenir(acteur.compteId(), annee), null);
    }

    /**
     * Contrôle de dates saisies mais pas encore enregistrées (le brouillon de l'éditeur) face aux fréquences de mon profil.
     * Rien n'est écrit ni vérifié d'autre : la saisie, elle, reste contrôlée à l'enregistrement.
     */
    @Transactional(readOnly = true)
    List<FrequencyCheck> controlerBrouillon(Acteur acteur, List<PlanLineInput> lignes) {
        exigerProfilPlanning(acteur);
        List<PlanLineInput> saisie = lignes == null ? List.of() : lignes;
        Map<UUID, Integer> lots = new HashMap<>();
        Set<UUID> lotIds = new HashSet<>();
        saisie.stream().map(PlanLineInput::lotId).filter(java.util.Objects::nonNull).forEach(lotIds::add);
        if (!lotIds.isEmpty()) {
            jdbc.sql("select id, numero from referentiel.lot where id in (:ids)").param("ids", lotIds)
                    .query((rs, n) -> {
                        lots.put(rs.getObject("id", UUID.class), rs.getInt("numero"));
                        return null;
                    }).list();
        }
        Map<UUID, String> sections = new HashMap<>();
        Set<UUID> sectionIds = new HashSet<>();
        saisie.stream().map(PlanLineInput::sectionId).filter(java.util.Objects::nonNull).forEach(sectionIds::add);
        if (!sectionIds.isEmpty()) {
            jdbc.sql("select id, nom from referentiel.section where id in (:ids)").param("ids", sectionIds)
                    .query((rs, n) -> {
                        sections.put(rs.getObject("id", UUID.class), rs.getString("nom"));
                        return null;
                    }).list();
        }
        Map<String, String> nomsPlantations = nomsDePlantations(saisie);
        List<PlanLine> vues = saisie.stream().map(l -> {
            String ref = l.plantationRef() == null || l.plantationRef().isBlank() ? null : l.plantationRef().strip();
            return new PlanLine(null, l.date(), l.endDate() == null ? l.date() : l.endDate(),
                    l.activityId(), l.lotId(), l.lotId() == null ? null : lots.get(l.lotId()), l.sectionId(),
                    l.sectionId() == null ? null : sections.get(l.sectionId()), ref, l.groupId(), List.of(),
                    ref == null ? null : nomsPlantations.get(ref));
        }).toList();
        return activitesDuProfil(acteur.profil(), true).stream()
                .map(a -> ControleFrequences.controler(a, vues.stream().filter(l -> l.activityId().equals(a.id())).toList()))
                .toList();
    }

    /** Nom des plantations citées par des lignes pas encore enregistrées (identifiant en texte -> nom) ; les identifiants inconnus sont ignorés. */
    private Map<String, String> nomsDePlantations(List<PlanLineInput> lignes) {
        Set<UUID> ids = new HashSet<>();
        for (PlanLineInput l : lignes) {
            if (l.plantationRef() != null && !l.plantationRef().isBlank()) {
                try {
                    ids.add(UUID.fromString(l.plantationRef().strip()));
                } catch (IllegalArgumentException ignoree) {
                    // identifiant invalide : pas de nom, l'enregistrement le refusera
                }
            }
        }
        Map<String, String> noms = new HashMap<>();
        if (!ids.isEmpty()) {
            jdbc.sql("select id_plantation, nom_plantation from plantation.plantation where id_plantation in (:ids)")
                    .param("ids", ids).query((rs, n) -> {
                        noms.put(rs.getObject("id_plantation", UUID.class).toString(), rs.getString("nom_plantation"));
                        return null;
                    }).list();
        }
        return noms;
    }

    /** Contrôle du planning d'un collaborateur du secteur (chef secteur). */
    @Transactional(readOnly = true)
    List<FrequencyCheck> controlerPlanDeLEquipe(Acteur cs, UUID planId) {
        return controler(planDeLEquipe(cs, planId), null);
    }

    /** Une ligne de résultat par activité du profil du titulaire ; {@code seulement} restreint à une activité. */
    private List<FrequencyCheck> controler(PlanRow plan, UUID seulement) {
        AnnualPlan complet = construire(plan);
        return activitesDuProfil(complet.account().profile(), true).stream()
                .filter(a -> seulement == null || a.id().equals(seulement))
                .map(a -> ControleFrequences.controler(a, complet.lines().stream().filter(l -> l.activityId().equals(a.id())).toList()))
                .toList();
    }

    /** En mode BLOQUER, refuse (422) une soumission dont les dates ne respectent pas les fréquences. */
    private void exigerFrequencesConformes(PlanRow plan, UUID seulement) {
        if (!bloquerSurFrequences) {
            return;
        }
        List<FrequencyCheck> ko = controler(plan, seulement).stream().filter(c -> !c.ok()).toList();
        if (!ko.isEmpty()) {
            FrequencyCheck premier = ko.get(0);
            int autres = ko.stream().mapToInt(c -> c.issues().size()).sum() - 1;
            throw new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "FREQUENCES_NON_CONFORMES",
                    "Les dates de « " + premier.label() + " » ne respectent pas la fréquence : " + premier.issues().get(0)
                            + (autres > 0 ? " (et " + autres + " autre" + (autres > 1 ? "s" : "") + " point" + (autres > 1 ? "s" : "")
                            + " ; voir le contrôle des fréquences)" : ""));
        }
    }

    // ------------------------------------------------------------------ mon planning

    /** Crée un planning vide en brouillon s'il n'existe pas encore. */
    @Transactional
    public AnnualPlan monPlanning(Acteur acteur, int annee) {
        exigerProfilPlanning(acteur);
        return construire(obtenir(acteur.compteId(), annee));
    }

    @Transactional
    AnnualPlan remplacerMesLignes(Acteur acteur, int annee, List<PlanLineInput> lignes) {
        exigerProfilPlanning(acteur);
        return remplacer(acteur.compteId(), annee, lignes, "TITULAIRE");
    }

    @Transactional
    AnnualPlan soumettreMonPlanning(Acteur acteur, int annee) {
        exigerProfilPlanning(acteur);
        return soumettre(acteur.compteId(), annee, false);
    }

    /** Rouvre mon planning validé pour le modifier (voir {@link #rouvrir}). */
    @Transactional
    AnnualPlan rouvrirMonPlanning(Acteur acteur, int annee) {
        exigerProfilPlanning(acteur);
        return rouvrir(acteur.compteId(), annee);
    }

    /** Soumet une seule activité au chef secteur ; ses dates sont verrouillées jusqu'à la décision. Titulaire seulement, jamais le CS. */
    @Transactional
    AnnualPlan soumettreActivite(Acteur acteur, int annee, UUID activiteId) {
        exigerProfilPlanning(acteur);
        if (acteur.estProfil(Acteur.CHEF_SECTEUR)) {
            throw refuse("Le chef secteur n'a personne au-dessus de lui : il soumet son planning entier, qui est validé d'office.");
        }
        PlanRow plan = verrouiller(acteur.compteId(), annee);
        if (!"BROUILLON".equals(plan.statut())) {
            throw conflit("Le planning est déjà " + (plan.statut().equals("SOUMIS") ? "soumis" : "validé") + ".");
        }
        int lignes = jdbc.sql("select count(*) from planning.ligne_planning where plan_id = :p and activite_id = :a and supprime_le is null")
                .param("p", plan.id()).param("a", activiteId).query(Integer.class).single();
        if (lignes == 0) {
            throw invalide("Cette activité n'a aucune date dans le planning : rien à soumettre.");
        }
        exigerFrequencesConformes(plan, activiteId);
        String actuel = jdbc.sql("select statut from planning.soumission_activite where plan_id = :p and activite_id = :a")
                .param("p", plan.id()).param("a", activiteId).query(String.class).optional().orElse(null);
        if ("SOUMIS".equals(actuel) || "VALIDE".equals(actuel)) {
            throw conflit("Cette activité est déjà " + ("SOUMIS".equals(actuel) ? "soumise" : "validée") + ".");
        }
        jdbc.sql("""
                        insert into planning.soumission_activite (plan_id, activite_id) values (:p, :a)
                        on conflict (plan_id, activite_id) do update
                           set statut = 'SOUMIS', soumis_le = now(), decide_le = null, decide_par = null, motif = null
                        """)
                .param("p", plan.id()).param("a", activiteId).update();
        return construire(plan);
    }

    // ------------------------------------------------------------------ équipe et saisie par la secrétaire

    /** Un plan par collaborateur actif du secteur, y compris ceux qui n'en ont pas encore (vide, sans identifiant). */
    @Transactional(readOnly = true)
    List<AnnualPlan> equipe(Acteur acteur, int annee) {
        verifierAnnee(annee);
        boolean cs = acteur.estProfil(Acteur.CHEF_SECTEUR);
        if (!cs && !acteur.estProfil("SE")) {
            throw refuse("L'équipe du secteur est réservée au chef secteur et à la secrétaire.");
        }
        Set<UUID> secteurs = perimetres.de(acteur).secteursEntiers();
        if (secteurs.isEmpty()) {
            return List.of();
        }
        List<PersonRef> membres = jdbc.sql("""
                        select c.id, c.matricule, c.profil, u.nom, u.prenoms
                          from iam.compte c join iam.utilisateur u on u.id = c.utilisateur_id
                         where c.statut = 'ACTIF' and c.supprime_le is null and c.operateur_id = :op and c.id <> :self
                           and c.profil in (:profils)
                           and exists (select 1 from iam.affectation f where f.compte_id = c.id and f.fin is null
                                          and f.supprime_le is null and f.secteur_id in (:secteurs))
                         order by u.nom, u.prenoms, c.id
                        """)
                .param("op", acteur.operateurId()).param("self", acteur.compteId())
                .param("profils", cs ? EQUIPE_DU_CS : EQUIPE_DE_LA_SECRETAIRE).param("secteurs", secteurs)
                .query(PlanningService::personne).list();
        if (membres.isEmpty()) {
            return List.of();
        }
        Map<UUID, PlanRow> existants = new HashMap<>();
        jdbc.sql(SELECT_PLAN + " where p.compte_id in (:ids) and p.annee = :annee and p.supprime_le is null")
                .param("ids", membres.stream().map(PersonRef::id).toList()).param("annee", annee)
                .query(PlanningService::ligne).list().forEach(r -> existants.put(r.compteId(), r));
        Map<UUID, AnnualPlan> construits = new HashMap<>();
        construire(new ArrayList<>(existants.values())).forEach(p -> construits.put(p.account().id(), p));
        List<AnnualPlan> sortie = new ArrayList<>();
        for (PersonRef m : membres) {
            sortie.add(construits.getOrDefault(m.id(), new AnnualPlan(null, m, annee, "BROUILLON", List.of(), null, List.of(), null, null)));
        }
        return sortie;
    }

    @Transactional
    AnnualPlan planDuCollaborateur(Acteur secretaire, UUID cible, int annee) {
        exigerSecretaireDe(secretaire, cible);
        return construire(obtenir(cible, annee));
    }

    @Transactional
    AnnualPlan remplacerLignesDuCollaborateur(Acteur secretaire, UUID cible, int annee, List<PlanLineInput> lignes) {
        exigerSecretaireDe(secretaire, cible);
        return remplacer(cible, annee, lignes, "SECRETAIRE");
    }

    @Transactional
    AnnualPlan soumettreDuCollaborateur(Acteur secretaire, UUID cible, int annee) {
        exigerSecretaireDe(secretaire, cible);
        return soumettre(cible, annee, true);
    }

    @Transactional
    AnnualPlan rouvrirDuCollaborateur(Acteur secretaire, UUID cible, int annee) {
        exigerSecretaireDe(secretaire, cible);
        return rouvrir(cible, annee);
    }

    // ------------------------------------------------------------------ décisions du chef secteur

    @Transactional
    AnnualPlan valider(Acteur cs, UUID planId) {
        PlanRow plan = planDeLEquipe(cs, planId);
        int n = jdbc.sql("update planning.plan_annuel set statut = 'VALIDE', valide_le = now(), valide_par = :cs where id = :id and statut = 'SOUMIS'")
                .param("id", planId).param("cs", cs.compteId()).update();
        if (n == 0) {
            throw conflit("Seul un planning soumis peut être validé.");
        }
        // Les activités soumises une à une sont couvertes par la validation du planning.
        jdbc.sql("update planning.soumission_activite set statut = 'VALIDE', decide_le = now(), decide_par = :cs where plan_id = :id and statut = 'SOUMIS'")
                .param("id", planId).param("cs", cs.compteId()).update();
        notifications.creer(plan.compteId(), "PLANNING_VALIDE", "Planning validé",
                "Votre planning " + plan.annee() + " a été validé par votre chef secteur.", "success", planId);
        return construire(recharger(planId));
    }

    /** Le planning repasse en brouillon avec le motif ; ses activités encore soumises sont rejetées avec le même motif. */
    @Transactional
    AnnualPlan rejeter(Acteur cs, UUID planId, String motif) {
        PlanRow plan = planDeLEquipe(cs, planId);
        int n = jdbc.sql("update planning.plan_annuel set statut = 'BROUILLON', soumis_le = null, rejet_motif = :m, rejet_le = now() where id = :id and statut = 'SOUMIS'")
                .param("id", planId).param("m", motif.strip()).update();
        if (n == 0) {
            throw conflit("Seul un planning soumis peut être rejeté.");
        }
        jdbc.sql("update planning.soumission_activite set statut = 'REJETE', decide_le = now(), decide_par = :cs, motif = :m where plan_id = :id and statut = 'SOUMIS'")
                .param("id", planId).param("cs", cs.compteId()).param("m", motif.strip()).update();
        notifications.creer(plan.compteId(), "PLANNING_REJETE", "Planning rejeté",
                "Votre planning " + plan.annee() + " a été rejeté : " + motif.strip(), "warning", planId);
        return construire(recharger(planId));
    }

    @Transactional
    AnnualPlan validerActivite(Acteur cs, UUID planId, UUID activiteId) {
        PlanRow plan = planDeLEquipe(cs, planId);
        int n = jdbc.sql("update planning.soumission_activite set statut = 'VALIDE', decide_le = now(), decide_par = :cs, motif = null where plan_id = :p and activite_id = :a and statut = 'SOUMIS'")
                .param("p", planId).param("a", activiteId).param("cs", cs.compteId()).update();
        if (n == 0) {
            throw conflit("Seule une activité soumise peut être validée.");
        }
        notifications.creer(plan.compteId(), "ACTIVITE_VALIDEE", "Activité validée",
                "« " + libelle(activiteId) + " » de votre planning " + plan.annee() + " a été validée.", "success", planId);
        return construire(recharger(planId));
    }

    @Transactional
    AnnualPlan rejeterActivite(Acteur cs, UUID planId, UUID activiteId, String motif) {
        PlanRow plan = planDeLEquipe(cs, planId);
        int n = jdbc.sql("update planning.soumission_activite set statut = 'REJETE', decide_le = now(), decide_par = :cs, motif = :m where plan_id = :p and activite_id = :a and statut = 'SOUMIS'")
                .param("p", planId).param("a", activiteId).param("cs", cs.compteId()).param("m", motif.strip()).update();
        if (n == 0) {
            throw conflit("Seule une activité soumise peut être rejetée.");
        }
        notifications.creer(plan.compteId(), "ACTIVITE_REJETEE", "Activité rejetée",
                "« " + libelle(activiteId) + " » de votre planning " + plan.annee() + " a été rejetée : " + motif.strip(), "warning", planId);
        return construire(recharger(planId));
    }

    // ------------------------------------------------------------------ cœur : lignes et soumission

    private AnnualPlan remplacer(UUID compte, int annee, List<PlanLineInput> entree, String saisiPar) {
        PlanRow plan = verrouiller(compte, annee);
        if (!"BROUILLON".equals(plan.statut())) {
            throw conflit("Le planning est " + ("SOUMIS".equals(plan.statut()) ? "soumis" : "validé") + " : il n'est plus modifiable.");
        }
        List<PlanLineInput> lignes = entree == null ? List.of() : entree;
        verifierLignes(compte, annee, lignes);

        Set<UUID> verrouillees = new HashSet<>(jdbc.sql("select activite_id from planning.soumission_activite where plan_id = :p and statut in ('SOUMIS', 'VALIDE')")
                .param("p", plan.id()).query(UUID.class).list());
        // Les lignes d'une activité soumise ou validée ne bougent pas : le client doit les renvoyer à l'identique.
        List<String> existantesVerrouillees = new ArrayList<>(jdbc.sql("select activite_id, date_debut, date_fin, lot_id, section_id, plantation_id::text as plantation_ref, groupe_id from planning.ligne_planning where plan_id = :p and supprime_le is null")
                .param("p", plan.id()).query((rs, n) -> verrouillees.contains(rs.getObject("activite_id", UUID.class))
                        ? cle(rs.getObject("activite_id", UUID.class), rs.getObject("date_debut", LocalDate.class), rs.getObject("date_fin", LocalDate.class),
                        rs.getObject("lot_id", UUID.class), rs.getObject("section_id", UUID.class), rs.getString("plantation_ref"), rs.getObject("groupe_id", UUID.class))
                        : null).list().stream().filter(java.util.Objects::nonNull).toList());
        List<String> recuesVerrouillees = lignes.stream().filter(l -> verrouillees.contains(l.activityId()))
                .map(l -> cle(l.activityId(), l.date(), l.endDate() == null ? l.date() : l.endDate(), l.lotId(), l.sectionId(), l.plantationRef(), l.groupId()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        java.util.Collections.sort(existantesVerrouillees);
        java.util.Collections.sort(recuesVerrouillees);
        if (!existantesVerrouillees.equals(recuesVerrouillees)) {
            throw conflit("Les dates d'une activité soumise ou validée ne peuvent pas être modifiées.");
        }

        // Les lignes inchangées gardent leur identifiant (les réalisations et le mobile s'y rattachent) ; seules les lignes
        // retirées ou modifiées sont supprimées, et une date déjà réalisée ne peut être ni supprimée ni modifiée.
        List<Existante> existantes = jdbc.sql("""
                        select l.id, l.activite_id, l.date_debut, l.date_fin, l.lot_id, l.section_id, l.plantation_id::text as plantation_ref, l.groupe_id,
                               exists (select 1 from planning.realisation r where r.ligne_id = l.id) as realisee
                          from planning.ligne_planning l where l.plan_id = :p and l.supprime_le is null
                         order by l.date_debut, l.id
                        """)
                .param("p", plan.id())
                .query((rs, n) -> new Existante(rs.getObject("id", UUID.class), rs.getObject("activite_id", UUID.class),
                        rs.getObject("date_debut", LocalDate.class),
                        cle(rs.getObject("activite_id", UUID.class), rs.getObject("date_debut", LocalDate.class), rs.getObject("date_fin", LocalDate.class),
                                rs.getObject("lot_id", UUID.class), rs.getObject("section_id", UUID.class), rs.getString("plantation_ref"), rs.getObject("groupe_id", UUID.class)),
                        rs.getBoolean("realisee"))).list();
        Map<String, java.util.ArrayDeque<Existante>> libres = new HashMap<>();
        for (Existante e : existantes) {
            if (!verrouillees.contains(e.activiteId())) {
                libres.computeIfAbsent(e.cle(), k -> new java.util.ArrayDeque<>()).add(e);
            }
        }
        Map<UUID, PlanLineInput> conservees = new HashMap<>();
        List<PlanLineInput> aInserer = new ArrayList<>();
        for (PlanLineInput l : lignes) {
            if (verrouillees.contains(l.activityId())) {
                continue;
            }
            var file = libres.get(cle(l.activityId(), l.date(), l.endDate() == null ? l.date() : l.endDate(), l.lotId(), l.sectionId(), l.plantationRef(), l.groupId()));
            Existante trouvee = file == null ? null : file.poll();
            if (trouvee != null) {
                conservees.put(trouvee.id(), l);
            } else {
                aInserer.add(l);
            }
        }
        for (var file : libres.values()) {
            for (Existante retiree : file) {
                if (retiree.realisee()) {
                    throw conflit("La date du " + retiree.debut() + " a déjà été réalisée : elle ne peut être ni supprimée ni modifiée.");
                }
                jdbc.sql("update planning.ligne_planning set supprime_le = now(), supprime_par = util.acteur() where id = :id")
                        .param("id", retiree.id()).update();
            }
        }
        conservees.forEach(this::synchroniserInvites);
        for (PlanLineInput l : aInserer) {
            UUID ligneId = jdbc.sql("""
                            insert into planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id, section_id, plantation_id, groupe_id)
                            values (:p, :a, :d, :f, :lot, :section, cast(:plantation as uuid), :groupe)
                            returning id
                            """)
                    .param("p", plan.id()).param("a", l.activityId()).param("d", l.date()).param("f", l.endDate() == null ? l.date() : l.endDate())
                    .param("lot", l.lotId()).param("section", l.sectionId())
                    .param("plantation", l.plantationRef() == null || l.plantationRef().isBlank() ? null : l.plantationRef().strip())
                    .param("groupe", l.groupId()).query(UUID.class).single();
            synchroniserInvites(ligneId, l);
        }
        jdbc.sql("update planning.plan_annuel set saisi_par = :s, saisi_le = now() where id = :id").param("s", saisiPar).param("id", plan.id()).update();
        return construire(recharger(plan.id()));
    }

    /** Ligne déjà enregistrée d'un plan : identifiant, clé de comparaison et existence d'une réalisation. */
    private record Existante(UUID id, UUID activiteId, LocalDate debut, String cle, boolean realisee) {
    }

    /** Aligne les invités d'une ligne sur ceux reçus : seuls les écarts sont écrits. */
    private void synchroniserInvites(UUID ligneId, PlanLineInput l) {
        Set<UUID> voulus = new java.util.LinkedHashSet<>(invitesDistincts(l));
        Set<UUID> actuels = new HashSet<>(jdbc.sql("select participant_id from planning.ligne_invite where ligne_id = :l")
                .param("l", ligneId).query(UUID.class).list());
        for (UUID invite : actuels) {
            if (!voulus.contains(invite)) {
                jdbc.sql("delete from planning.ligne_invite where ligne_id = :l and participant_id = :p")
                        .param("l", ligneId).param("p", invite).update();
            }
        }
        for (UUID invite : voulus) {
            if (!actuels.contains(invite)) {
                jdbc.sql("insert into planning.ligne_invite (ligne_id, participant_id, cree_par) values (:l, :p, util.acteur())")
                        .param("l", ligneId).param("p", invite).update();
            }
        }
    }

    /**
     * Rouvre un planning validé pour le modifier : il repasse en brouillon (à resoumettre au chef secteur, sauf pour le chef
     * secteur lui-même, validé d'office). Ses lignes et leurs identifiants sont conservés ; les soumissions par activité sont
     * levées pour que tout redevienne modifiable. Un planning soumis attend la décision du chef secteur : il ne se rouvre pas.
     */
    private AnnualPlan rouvrir(UUID compte, int annee) {
        PlanRow plan = verrouiller(compte, annee);
        if (!"VALIDE".equals(plan.statut())) {
            throw conflit("SOUMIS".equals(plan.statut())
                    ? "Le planning est soumis : il attend la décision du chef secteur."
                    : "Le planning est déjà modifiable.");
        }
        jdbc.sql("update planning.plan_annuel set statut = 'BROUILLON', soumis_le = null, valide_le = null, valide_par = null, rejet_motif = null, rejet_le = null where id = :id")
                .param("id", plan.id()).update();
        jdbc.sql("delete from planning.soumission_activite where plan_id = :p").param("p", plan.id()).update();
        return construire(recharger(plan.id()));
    }

    /** Soumet le plan : le chef secteur est validé d'office (personne au-dessus), les autres passent à SOUMIS. */
    private AnnualPlan soumettre(UUID compte, int annee, boolean parSecretaire) {
        PlanRow plan = verrouiller(compte, annee);
        if (!"BROUILLON".equals(plan.statut())) {
            throw conflit("Le planning est déjà " + ("SOUMIS".equals(plan.statut()) ? "soumis" : "validé") + ".");
        }
        int lignes = jdbc.sql("select count(*) from planning.ligne_planning where plan_id = :p and supprime_le is null").param("p", plan.id()).query(Integer.class).single();
        if (lignes == 0) {
            throw invalide("Le planning est vide : ajoutez au moins une activité avant de le soumettre.");
        }
        exigerFrequencesConformes(plan, null);
        String profil = jdbc.sql("select profil from iam.compte where id = :id").param("id", compte).query(String.class).single().strip();
        boolean valideDOffice = "CS".equals(profil);
        if (valideDOffice) {
            jdbc.sql("update planning.plan_annuel set statut = 'VALIDE', soumis_le = now(), valide_le = now(), rejet_motif = null, rejet_le = null where id = :id")
                    .param("id", plan.id()).update();
        } else {
            jdbc.sql("update planning.plan_annuel set statut = 'SOUMIS', soumis_le = now(), rejet_motif = null, rejet_le = null where id = :id")
                    .param("id", plan.id()).update();
        }
        if (parSecretaire) {
            notifications.creer(compte, "PLANNING_SOUMIS_PAR_SECRETAIRE", "Planning soumis",
                    valideDOffice ? "La secrétaire a enregistré et validé votre planning " + annee + "."
                            : "La secrétaire a soumis votre planning " + annee + " à votre chef secteur.", "info", plan.id());
        }
        return construire(recharger(plan.id()));
    }

    // ------------------------------------------------------------------ contrôles

    /** Contrôles d'une saisie, avec le numéro de ligne (à partir de 1) ; la base revérifie année, profil, visite d'un jour. */
    /** Invités d'une ligne sans doublon, dans l'ordre reçu. */
    private static List<UUID> invitesDistincts(PlanLineInput l) {
        return l.inviteeIds() == null ? List.of() : l.inviteeIds().stream().filter(java.util.Objects::nonNull).distinct().toList();
    }

    private void verifierLignes(UUID compte, int annee, List<PlanLineInput> lignes) {
        if (lignes.isEmpty()) {
            return;
        }
        Map<UUID, ActiviteInfo> activites = new HashMap<>();
        jdbc.sql("select id, libelle, categorie, actif, planifiee from planning.activite where supprime_le is null and id in (:ids)")
                .param("ids", lignes.stream().map(PlanLineInput::activityId).distinct().toList())
                .query((rs, n) -> activites.put(rs.getObject("id", UUID.class), new ActiviteInfo(rs.getObject("id", UUID.class),
                        rs.getString("libelle"), rs.getString("categorie"), rs.getBoolean("actif"), rs.getBoolean("planifiee")))).list();
        UUID operateur = jdbc.sql("select operateur_id from iam.compte where id = :id").param("id", compte).query(UUID.class).single();

        Set<UUID> lotsDemandes = new HashSet<>();
        Set<UUID> sectionsDemandees = new HashSet<>();
        Set<UUID> groupesDemandes = new HashSet<>();
        lignes.forEach(l -> {
            if (l.lotId() != null) {
                lotsDemandes.add(l.lotId());
            }
            if (l.sectionId() != null) {
                sectionsDemandees.add(l.sectionId());
            }
            if (l.groupId() != null) {
                groupesDemandes.add(l.groupId());
            }
        });
        Set<UUID> lotsAutorises = lotsDemandes.isEmpty() ? Set.of() : new HashSet<>(jdbc.sql("""
                        select l.id from referentiel.lot l
                         where l.id in (:ids) and l.supprime_le is null
                           and exists (select 1 from gestion.attribution_lot al join gestion.contrat c on c.id = al.contrat_id
                                        where al.lot_id = l.id and c.operateur_id = :op and al.periode @> current_date)
                           and l.secteur_id in (select f.secteur_id from iam.affectation f
                                                 where f.compte_id = :compte and f.fin is null and f.supprime_le is null)
                        """).param("ids", lotsDemandes).param("op", operateur).param("compte", compte).query(UUID.class).list());
        Map<UUID, UUID> lotDeSection = new HashMap<>();
        if (!sectionsDemandees.isEmpty()) {
            jdbc.sql("select id, lot_id from referentiel.section where id in (:ids) and supprime_le is null").param("ids", sectionsDemandees)
                    .query((rs, n) -> lotDeSection.put(rs.getObject("id", UUID.class), rs.getObject("lot_id", UUID.class))).list();
        }
        Map<UUID, UUID> lotDeGroupe = new HashMap<>();
        if (!groupesDemandes.isEmpty()) {
            jdbc.sql("select id, lot_id from planning.groupe_vulgarisation where id in (:ids) and supprime_le is null").param("ids", groupesDemandes)
                    .query((rs, n) -> lotDeGroupe.put(rs.getObject("id", UUID.class), rs.getObject("lot_id", UUID.class))).list();
        }

        int numero = 0;
        for (PlanLineInput l : lignes) {
            numero++;
            String ou = "Ligne " + numero + " : ";
            ActiviteInfo a = activites.get(l.activityId());
            if (a == null) {
                throw invalide(ou + "activité inconnue.");
            }
            if (!a.actif()) {
                throw invalide(ou + "l'activité « " + a.libelle() + " » n'est plus proposée.");
            }
            LocalDate fin = l.endDate() == null ? l.date() : l.endDate();
            if (fin.isBefore(l.date())) {
                throw invalide(ou + "la date de fin précède la date de début.");
            }
            if (l.date().getYear() != annee || fin.getYear() != annee) {
                throw invalide(ou + "les dates doivent être dans l'année du planning (" + annee + ").");
            }
            if ("VISITE".equals(a.categorie())) {
                if (!fin.equals(l.date())) {
                    throw invalide(ou + "une visite se fait en un seul jour.");
                }
                if (l.plantationRef() == null || l.plantationRef().isBlank()) {
                    throw invalide(ou + "la plantation visitée est obligatoire pour une visite.");
                }
            }
            if (l.sectionId() != null && l.lotId() == null) {
                throw invalide(ou + "une section se donne avec son lot.");
            }
            if (l.lotId() != null && !lotsAutorises.contains(l.lotId())) {
                throw invalide(ou + "ce lot n'est pas dans le secteur de ce compte ou n'est pas confié à son opérateur.");
            }
            if (l.sectionId() != null && !l.lotId().equals(lotDeSection.get(l.sectionId()))) {
                throw invalide(ou + "cette section n'appartient pas à ce lot.");
            }
            if (l.groupId() != null && !java.util.Objects.equals(l.lotId(), lotDeGroupe.get(l.groupId()))) {
                throw invalide(ou + "ce groupe n'appartient pas à ce lot.");
            }
        }
        // Invités : des participants de l'opérateur du titulaire, non supprimés.
        Set<UUID> invites = new HashSet<>();
        lignes.forEach(l -> invites.addAll(invitesDistincts(l)));
        if (!invites.isEmpty()) {
            Set<UUID> valides = new HashSet<>(jdbc.sql("select id from planning.participant where id in (:ids) and operateur_id = :op and supprime_le is null")
                    .param("ids", invites).param("op", operateur).query(UUID.class).list());
            if (!valides.containsAll(invites)) {
                throw invalide("Un invité n'existe pas ou n'appartient pas à l'opérateur du titulaire.");
            }
        }
        // Plantations visitées : elles doivent exister, se trouver dans le lot de la ligne et ne pas être détruites à la date de la visite.
        plantations.verifier(lignes.stream().filter(l -> l.plantationRef() != null && !l.plantationRef().isBlank())
                .map(l -> new PlantationsDuPlanning.Citation(l.plantationRef().strip(), l.lotId(), l.date())).toList());
    }

    /** Le profil de l'appelant a-t-il un planning d'activité ? */
    public boolean aUnPlanning(Acteur acteur) {
        return PROFILS_PLANNING.contains(acteur.profil());
    }

    private void exigerProfilPlanning(Acteur acteur) {
        if (!aUnPlanning(acteur)) {
            throw refuse("Votre profil n'a pas de planning d'activité.");
        }
    }

    /** La secrétaire agit sur un collaborateur actif de son opérateur et de son secteur (CS compris), jamais sur une secrétaire. */
    private void exigerSecretaireDe(Acteur secretaire, UUID cible) {
        if (!secretaire.estProfil("SE")) {
            throw refuse("Seule la secrétaire saisit à la place d'un collaborateur.");
        }
        if (!estMembre(secretaire, cible, EQUIPE_DE_LA_SECRETAIRE)) {
            throw refuse("Ce compte n'est pas un collaborateur actif de votre secteur.");
        }
    }

    private PlanRow planDeLEquipe(Acteur cs, UUID planId) {
        PlanRow plan = jdbc.sql(SELECT_PLAN + " where p.id = :id and p.supprime_le is null").param("id", planId)
                .query(PlanningService::ligne).optional()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Planning introuvable."));
        if (!cs.estProfil(Acteur.CHEF_SECTEUR) || !estMembre(cs, plan.compteId(), EQUIPE_DU_CS)) {
            throw refuse("Ce planning n'est pas celui d'un collaborateur de votre secteur.");
        }
        return plan;
    }

    private boolean estMembre(Acteur acteur, UUID cible, List<String> profils) {
        Set<UUID> secteurs = perimetres.de(acteur).secteursEntiers();
        if (secteurs.isEmpty() || perimetres.de(acteur).etendue() != Perimetre.Etendue.AFFECTATIONS) {
            return false;
        }
        return jdbc.sql("""
                        select exists (select 1 from iam.compte c
                                        where c.id = :id and c.statut = 'ACTIF' and c.supprime_le is null and c.operateur_id = :op
                                          and c.profil in (:profils)
                                          and exists (select 1 from iam.affectation f where f.compte_id = c.id and f.fin is null
                                                         and f.supprime_le is null and f.secteur_id in (:secteurs)))
                        """)
                .param("id", cible).param("op", acteur.operateurId()).param("profils", profils).param("secteurs", secteurs)
                .query(Boolean.class).single();
    }

    // ------------------------------------------------------------------ accès aux plans

    private static final String SELECT_PLAN = """
            select p.id, p.compte_id, p.annee, p.statut, p.rejet_le, p.rejet_motif, p.saisi_par, p.saisi_le
              from planning.plan_annuel p""";

    private static PlanRow ligne(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new PlanRow(rs.getObject("id", UUID.class), rs.getObject("compte_id", UUID.class), rs.getInt("annee"),
                rs.getString("statut"), rs.getObject("rejet_le", OffsetDateTime.class), rs.getString("rejet_motif"),
                rs.getString("saisi_par"), rs.getObject("saisi_le", OffsetDateTime.class));
    }

    private static void verifierAnnee(int annee) {
        if (annee < 2000 || annee > 2100) {
            throw invalide("Année invalide : " + annee + ".");
        }
    }

    /** Lit le plan du compte pour l'année, en le créant (brouillon vide) s'il n'existe pas. */
    private PlanRow obtenir(UUID compte, int annee) {
        verifierAnnee(annee);
        jdbc.sql("insert into planning.plan_annuel (compte_id, annee) values (:c, :a) on conflict (compte_id, annee) where supprime_le is null do nothing")
                .param("c", compte).param("a", annee).update();
        return jdbc.sql(SELECT_PLAN + " where p.compte_id = :c and p.annee = :a and p.supprime_le is null").param("c", compte).param("a", annee)
                .query(PlanningService::ligne).single();
    }

    /** Comme {@link #obtenir} avec un verrou : deux saisies simultanées du même plan s'enchaînent. */
    private PlanRow verrouiller(UUID compte, int annee) {
        PlanRow p = obtenir(compte, annee);
        return jdbc.sql(SELECT_PLAN + " where p.id = :id for update").param("id", p.id()).query(PlanningService::ligne).single();
    }

    private PlanRow recharger(UUID planId) {
        return jdbc.sql(SELECT_PLAN + " where p.id = :id").param("id", planId).query(PlanningService::ligne).single();
    }

    private AnnualPlan construire(PlanRow plan) {
        return construire(List.of(plan)).get(0);
    }

    private List<AnnualPlan> construire(List<PlanRow> plans) {
        if (plans.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = plans.stream().map(PlanRow::id).toList();
        Map<UUID, PersonRef> personnes = new HashMap<>();
        jdbc.sql("select c.id, c.matricule, c.profil, u.nom, u.prenoms from iam.compte c join iam.utilisateur u on u.id = c.utilisateur_id where c.id in (:ids)")
                .param("ids", plans.stream().map(PlanRow::compteId).toList())
                .query(PlanningService::personne).list().forEach(p -> personnes.put(p.id(), p));
        Map<UUID, List<Invitee>> invites = new HashMap<>();
        jdbc.sql("""
                        select li.ligne_id, p.id, p.nom, p.prenoms, p.telephone, p.village
                          from planning.ligne_invite li
                          join planning.ligne_planning l on l.id = li.ligne_id and l.supprime_le is null
                          join planning.participant p on p.id = li.participant_id and p.supprime_le is null
                         where l.plan_id in (:ids)
                         order by p.nom, p.prenoms, p.id
                        """)
                .param("ids", ids)
                .query((rs, n) -> {
                    invites.computeIfAbsent(rs.getObject("ligne_id", UUID.class), k -> new ArrayList<>()).add(new Invitee(
                            rs.getObject("id", UUID.class), rs.getString("nom"), rs.getString("prenoms"), rs.getString("telephone"), rs.getString("village")));
                    return null;
                }).list();
        Map<UUID, List<PlanLine>> lignes = new HashMap<>();
        jdbc.sql("""
                        select l.plan_id, l.id, l.date_debut, l.date_fin, l.activite_id, l.lot_id, lot.numero, l.section_id, s.nom as section_nom,
                               l.plantation_id::text as plantation_ref, pl.nom_plantation as plantation_nom, l.groupe_id
                          from planning.ligne_planning l
                          left join referentiel.lot lot on lot.id = l.lot_id
                          left join referentiel.section s on s.id = l.section_id
                          left join plantation.plantation pl on pl.id_plantation = l.plantation_id
                         where l.plan_id in (:ids) and l.supprime_le is null
                         order by l.date_debut, l.date_fin, l.id
                        """)
                .param("ids", ids)
                .query((rs, n) -> {
                    lignes.computeIfAbsent(rs.getObject("plan_id", UUID.class), k -> new ArrayList<>()).add(new PlanLine(
                            rs.getObject("id", UUID.class), rs.getObject("date_debut", LocalDate.class), rs.getObject("date_fin", LocalDate.class),
                            rs.getObject("activite_id", UUID.class), rs.getObject("lot_id", UUID.class), rs.getObject("numero", Integer.class),
                            rs.getObject("section_id", UUID.class), rs.getString("section_nom"), rs.getString("plantation_ref"),
                            rs.getObject("groupe_id", UUID.class), invites.getOrDefault(rs.getObject("id", UUID.class), List.of()),
                            rs.getString("plantation_nom")));
                    return null;
                }).list();
        Map<UUID, List<Submission>> soumissions = new HashMap<>();
        jdbc.sql("select plan_id, activite_id, statut, decide_le, motif from planning.soumission_activite where plan_id in (:ids) order by soumis_le, activite_id")
                .param("ids", ids)
                .query((rs, n) -> {
                    String motif = rs.getString("motif");
                    soumissions.computeIfAbsent(rs.getObject("plan_id", UUID.class), k -> new ArrayList<>()).add(new Submission(
                            rs.getObject("activite_id", UUID.class), rs.getString("statut"),
                            motif == null ? null : new Rejection(motif, rs.getObject("decide_le", OffsetDateTime.class))));
                    return null;
                }).list();

        List<AnnualPlan> sortie = new ArrayList<>();
        for (PlanRow p : plans) {
            sortie.add(new AnnualPlan(p.id(), personnes.get(p.compteId()), p.annee(), p.statut(),
                    lignes.getOrDefault(p.id(), List.of()),
                    p.rejetMotif() == null ? null : new Rejection(p.rejetMotif(), p.rejetLe()),
                    soumissions.getOrDefault(p.id(), List.of()),
                    p.saisiLe() == null ? null : ("SECRETAIRE".equals(p.saisiPar()) ? "SECRETARY" : "SELF"), p.saisiLe()));
        }
        return sortie;
    }

    private static PersonRef personne(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new PersonRef(rs.getObject("id", UUID.class), rs.getString("matricule"), rs.getString("profil").strip(),
                rs.getString("nom"), rs.getString("prenoms"));
    }

    private String libelle(UUID activiteId) {
        return jdbc.sql("select libelle from planning.activite where id = :id").param("id", activiteId).query(String.class).optional().orElse("Activité");
    }

    private static String cle(UUID activite, LocalDate debut, LocalDate fin, UUID lot, UUID section, String plantation, UUID groupe) {
        return String.join("|", String.valueOf(activite), String.valueOf(debut), String.valueOf(fin), String.valueOf(lot),
                String.valueOf(section), plantation == null || plantation.isBlank() ? "null" : plantation.strip(), String.valueOf(groupe));
    }

    private static BusinessException refuse(String message) {
        return new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", message);
    }

    private static BusinessException invalide(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", message);
    }

    private static BusinessException conflit(String message) {
        return new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES", message);
    }
}
