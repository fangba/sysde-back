package ci.sysde.iam.compte;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.common.Page;
import ci.sysde.common.PageRequete;
import ci.sysde.common.TriSql;
import ci.sysde.iam.compte.CompteDtos.Account;
import ci.sysde.iam.compte.CompteDtos.AccountInput;
import ci.sysde.iam.compte.CompteDtos.AccountWithPassword;
import ci.sysde.iam.compte.CompteDtos.PersonInput;
import ci.sysde.security.Acteur;
import ci.sysde.security.EtatCompteService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Gestion des comptes (PRO, COM). La base porte les règles : hiérarchie de création, autorité sur un compte
 * ({@code iam.acteur_autorise}), motif obligatoire, coupure des sessions à la désactivation, historique des profils.
 * Ici : le périmètre de lecture, la recherche, le mot de passe temporaire et l'invalidation du cache d'état.
 */
@Service
class ComptesService {

    private static final String SELECT = """
            select c.id, c.utilisateur_id, c.matricule, c.reference_compte, c.numero, c.profil, p.libelle as profil_libelle,
                   c.operateur_id, o.acronyme, u.nom, u.prenoms, u.email, u.telephone, c.statut,
                   c.doit_changer_mot_de_passe, c.derniere_connexion, c.cree_le,
                   (select f.secteur_id from iam.affectation f where f.compte_id = c.id and f.fin is null and f.supprime_le is null
                     order by f.debut, f.id limit 1) as secteur_id,
                   (select l.numero from iam.affectation f join referentiel.lot l on l.id = coalesce(f.lot_id, (select s.lot_id from referentiel.section s where s.id = f.section_id))
                     where f.compte_id = c.id and f.fin is null and f.supprime_le is null order by f.debut, f.id limit 1) as lot_numero,
                   (select string_agg(s.nom, ', ' order by s.nom) from iam.affectation f join referentiel.section s on s.id = f.section_id
                     where f.compte_id = c.id and f.fin is null and f.supprime_le is null) as sections
              from iam.compte c
              join iam.utilisateur u on u.id = c.utilisateur_id
              join iam.profil p on p.code = c.profil
              join referentiel.operateur o on o.id = c.operateur_id
             where c.supprime_le is null""";

    private static final Map<String, String> TRIS = Map.of(
            "matricule", "c.matricule",
            "lastName", "lower(u.nom)",
            "profile", "p.ordre",
            "status", "c.statut",
            "createdAt", "c.cree_le");

    /** Territoire d'affectation recherché ; tout est optionnel. */
    record Territoire(UUID secteur, Integer lot, String section) {
        boolean vide() {
            return secteur == null && lot == null && (section == null || section.isBlank());
        }
    }

    private final JdbcClient jdbc;
    private final PorteeComptes portees;
    private final PasswordEncoder encodeur;
    private final EtatCompteService etats;

    ComptesService(JdbcClient jdbc, PorteeComptes portees, PasswordEncoder encodeur, EtatCompteService etats) {
        this.jdbc = jdbc;
        this.portees = portees;
        this.encodeur = encodeur;
        this.etats = etats;
    }

    // ------------------------------------------------------------------ lecture

    /** Recherche paginée dans le périmètre de l'appelant ; {@code q} cherche dans le nom, les prénoms et le matricule. */
    @Transactional(readOnly = true)
    Page<Account> lister(Acteur acteur, String q, String profil, String statut, UUID operateur, Territoire territoire, String matricule, String nom, PageRequete page, String sort) {
        PorteeComptes.Condition portee = portees.de(acteur);
        StringBuilder where = new StringBuilder(" and (").append(portee.sql()).append(")");
        Map<String, Object> params = new java.util.HashMap<>(portee.params());
        if (q != null && !q.isBlank()) {
            // Sans casse ni accents (comme la recherche du front) ; % et _ saisis sont du texte.
            where.append(" and (util.sans_accent(u.nom || ' ' || u.prenoms) like util.sans_accent(:q) or lower(c.matricule) like util.sans_accent(:q))");
            params.put("q", contient(q));
        }
        if (profil != null && !profil.isBlank()) {
            // Un ou plusieurs profils, séparés par des virgules (ex. « CF,CO,MO »).
            where.append(" and c.profil in (:profils)");
            params.put("profils", java.util.Arrays.stream(profil.split(",")).map(String::strip).filter(x -> !x.isEmpty()).toList());
        }
        // Filtres de colonne : le matricule et le nom se cherchent séparément (contient, sans casse ni accents).
        if (matricule != null && !matricule.isBlank()) {
            where.append(" and util.sans_accent(c.matricule) like util.sans_accent(:matricule)");
            params.put("matricule", contient(matricule));
        }
        if (nom != null && !nom.isBlank()) {
            where.append(" and util.sans_accent(u.nom || ' ' || u.prenoms) like util.sans_accent(:nom)");
            params.put("nom", contient(nom));
        }
        if (statut != null && !statut.isBlank()) {
            where.append(" and c.statut = :statut");
            params.put("statut", statut);
        }
        if (operateur != null) {
            where.append(" and c.operateur_id = :operateur");
            params.put("operateur", operateur);
        }
        if (territoire != null && !territoire.vide()) {
            // Une seule affectation en cours doit satisfaire tous les critères (secteur, lot, section) à la fois.
            StringBuilder t = new StringBuilder(" and exists (select 1 from iam.affectation f"
                    + " left join referentiel.section fs on fs.id = f.section_id"
                    + " left join referentiel.lot fl on fl.id = coalesce(f.lot_id, fs.lot_id)"
                    + " where f.compte_id = c.id and f.fin is null and f.supprime_le is null");
            if (territoire.secteur() != null) {
                t.append(" and f.secteur_id = :tsecteur");
                params.put("tsecteur", territoire.secteur());
            }
            if (territoire.lot() != null) {
                t.append(" and fl.numero = :tlot");
                params.put("tlot", territoire.lot());
            }
            if (territoire.section() != null && !territoire.section().isBlank()) {
                t.append(" and util.sans_accent(fs.nom) like util.sans_accent(:tsection)");
                params.put("tsection", contient(territoire.section()));
            }
            where.append(t).append(")");
        }
        String ordre = TriSql.clause(sort, TRIS, "c.matricule asc", "c.id asc");
        long total = jdbc.sql("select count(*) from iam.compte c join iam.utilisateur u on u.id = c.utilisateur_id"
                        + " join iam.profil p on p.code = c.profil join referentiel.operateur o on o.id = c.operateur_id"
                        + " where c.supprime_le is null" + where)
                .params(params).query(Long.class).single();
        List<Account> contenu = jdbc.sql(SELECT + where + " order by " + ordre + " limit :limite offset :decalage")
                .params(params).param("limite", page.size()).param("decalage", page.decalage())
                .query(ComptesService::ligne).list();
        return Page.de(contenu, page, total);
    }

    /** Motif « contient » : % et _ saisis sont du texte. */
    private static String contient(String texte) {
        return "%" + texte.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    @Transactional(readOnly = true)
    Account lire(Acteur acteur, UUID id) {
        PorteeComptes.Condition portee = portees.de(acteur);
        return jdbc.sql(SELECT + " and (" + portee.sql() + ") and c.id = :id").params(portee.params()).param("id", id)
                .query(ComptesService::ligne).optional().orElseThrow(ComptesService::introuvable);
    }

    // ------------------------------------------------------------------ création et modification

    @Transactional
    AccountWithPassword creer(Acteur acteur, AccountInput in) {
        if (!jdbc.sql("select exists (select 1 from iam.profil where code = :p)").param("p", in.profile()).query(Boolean.class).single()) {
            throw invalide("Profil inconnu : " + in.profile() + ".");
        }
        if (!jdbc.sql("select exists (select 1 from referentiel.operateur where id = :o and supprime_le is null and actif)")
                .param("o", in.operatorId()).query(Boolean.class).single()) {
            throw invalide("Opérateur inconnu ou inactif.");
        }
        String acronyme = acronymeDe(in.operatorId());
        String numero = numeroDuMatricule(in.matricule(), in.number(), acronyme, in.profile());
        exigerMatriculeLibre(in.operatorId(), acronyme, in.profile(), numero, null);
        verifierEmailLibre(acteur, in.email(), null);
        UUID utilisateur = jdbc.sql("insert into iam.utilisateur (nom, prenoms, email, telephone) values (:n, :p, :e, :t) returning id")
                .param("n", in.lastName().strip()).param("p", in.firstName().strip())
                .param("e", vide(in.email())).param("t", vide(in.phone()))
                .query(UUID.class).single();
        String motDePasse = MotDePasseTemporaire.PAR_DEFAUT;
        // La base contrôle la hiérarchie (qui crée quel profil), le type d'organisme, la permission et attribue le matricule.
        UUID id = jdbc.sql("""
                        insert into iam.compte (utilisateur_id, operateur_id, profil, numero, statut, mot_de_passe_hash, doit_changer_mot_de_passe)
                        values (:u, :o, :p, :numero, 'ACTIF', :hash, true)
                        returning id
                        """)
                .param("u", utilisateur).param("o", in.operatorId()).param("p", in.profile()).param("numero", numero)
                .param("hash", encodeur.encode(motDePasse))
                .query(UUID.class).single();
        return new AccountWithPassword(lireSansPerimetre(id), motDePasse);
    }

    /** Nom, prénoms, e-mail et téléphone de la personne. Ni le profil, ni le matricule, ni l'opérateur. */
    @Transactional
    Account modifierPersonne(Acteur acteur, UUID id, PersonInput in) {
        Account compte = lireSansPerimetre(id);
        exigerAutorite(acteur, id, compte.profile());
        verifierEmailLibre(acteur, in.email(), compte.userId());
        jdbc.sql("update iam.utilisateur set nom = :n, prenoms = :p, email = :e, telephone = :t where id = :u")
                .param("u", compte.userId()).param("n", in.lastName().strip()).param("p", in.firstName().strip())
                .param("e", vide(in.email())).param("t", vide(in.phone())).update();
        return lireSansPerimetre(id);
    }

    // ------------------------------------------------------------------ états

    /** Désactive : sessions coupées par la base ; les jetons d'accès déjà émis sont rejetés dès que le cache est vidé. */
    @Transactional
    Account desactiver(Acteur acteur, UUID id, String motif) {
        refuserSurSoi(acteur, id);
        Account compte = lireSansPerimetre(id);
        if ("DESACTIVE".equals(compte.status())) {
            throw conflit("Ce compte est déjà désactivé.");
        }
        poserMotif(motif);
        jdbc.sql("update iam.compte set statut = 'DESACTIVE' where id = :id").param("id", id).update();
        etats.invalider(id);
        return lireSansPerimetre(id);
    }

    @Transactional
    Account reactiver(Acteur acteur, UUID id, String motif) {
        refuserSurSoi(acteur, id);
        Account compte = lireSansPerimetre(id);
        if (!"DESACTIVE".equals(compte.status())) {
            throw conflit("Ce compte n'est pas désactivé.");
        }
        poserMotif(motif);
        jdbc.sql("update iam.compte set statut = 'ACTIF' where id = :id").param("id", id).update();
        etats.invalider(id);
        return lireSansPerimetre(id);
    }

    /**
     * Réinitialisation (COM-07) : nouveau mot de passe temporaire à changer à la première connexion, échecs et verrou
     * effacés, toutes les sessions coupées (jetons de rafraîchissement révoqués, jetons d'accès émis avant refusés).
     */
    @Transactional
    AccountWithPassword reinitialiser(Acteur acteur, UUID id, String motif) {
        refuserSurSoi(acteur, id);
        Account compte = lireSansPerimetre(id);
        exigerAutorite(acteur, id, compte.profile());
        if (!"ACTIF".equals(compte.status())) {
            throw conflit("Seul un compte actif se réinitialise (réactivez-le d'abord).");
        }
        poserMotif(motif);
        String motDePasse = MotDePasseTemporaire.generer();
        jdbc.sql("""
                        update iam.compte
                           set mot_de_passe_hash = :hash, doit_changer_mot_de_passe = true, echecs_connexion = 0,
                               verrouille_jusqu_a = null, jetons_valides_depuis = now()
                         where id = :id
                        """)
                .param("id", id).param("hash", encodeur.encode(motDePasse)).update();
        jdbc.sql("update iam.jeton_rafraichissement set revoque_le = now() where compte_id = :id and revoque_le is null")
                .param("id", id).update();
        etats.invalider(id);
        return new AccountWithPassword(lireSansPerimetre(id), motDePasse);
    }

    // ------------------------------------------------------------------ profil et matricule

    /** Promotion, rétrogradation ou mouvement latéral (PRO-07) ; la base exige le motif et l'autorité, et clôt les affectations. */
    @Transactional
    Account changerProfil(Acteur acteur, UUID id, String profil, String motif) {
        refuserSurSoi(acteur, id);
        Account compte = lireSansPerimetre(id);
        if (compte.profile().equals(profil)) {
            throw conflit("Le compte a déjà ce profil.");
        }
        if (!jdbc.sql("select exists (select 1 from iam.profil where code = :p)").param("p", profil).query(Boolean.class).single()) {
            throw invalide("Profil inconnu : " + profil + ".");
        }
        poserMotif(motif);
        jdbc.sql("update iam.compte set profil = :p where id = :id").param("p", profil).param("id", id).update();
        etats.invalider(id);
        return lireSansPerimetre(id);
    }

    /**
     * Correction du matricule (COM-03) : administrateur seulement (règle de la base), l'ancien matricule est conservé en alias.
     * Le nouveau matricule est donné en entier ou par son seul numéro ; en entier, il est contrôlé en entier.
     */
    @Transactional
    Account corrigerMatricule(UUID id, String number, String matricule, String motif) {
        Account compte = lireSansPerimetre(id);
        String numero = numeroDuMatricule(matricule, number, compte.operatorAcronym(), compte.profile());
        if (numero == null) {
            throw invalide("Indiquez le nouveau matricule.");
        }
        if (compte.number().equals(numero)) {
            throw conflit("Le compte a déjà ce numéro.");
        }
        exigerMatriculeLibre(compte.operatorId(), compte.operatorAcronym(), compte.profile(), numero, id);
        poserMotif(motif);
        jdbc.sql("update iam.compte set numero = :n where id = :id").param("n", numero).param("id", id).update();
        etats.invalider(id);
        return lireSansPerimetre(id);
    }

    // ------------------------------------------------------------------ utilitaires

    /**
     * Les numéros se suivent par profil : {@code IDH-CD-00001} et {@code IDH-CS-00001} sont deux matricules différents et
     * coexistent. Un matricule est refusé s'il est déjà celui d'un compte, ou celui d'un ancien matricule de l'organisation
     * (jamais réattribué). {@code numero} absent : le serveur attribue le suivant du profil, rien à contrôler.
     */
    private void exigerMatriculeLibre(UUID operateur, String acronyme, String profil, String numero, UUID sauf) {
        if (numero == null || acronyme == null) {
            return;
        }
        String matricule = acronyme + "-" + profil + "-" + numero;
        boolean pris = jdbc.sql("""
                        select exists (select 1 from iam.compte c
                                        where c.operateur_id = :o and c.profil = :p and c.numero = :n
                                          and (cast(:sauf as uuid) is null or c.id <> :sauf))
                            or exists (select 1 from iam.alias_matricule am
                                        where am.operateur_id = :o and am.ancien_matricule = :m
                                          and (cast(:sauf as uuid) is null or am.compte_id <> :sauf))
                        """)
                .param("o", operateur).param("p", profil).param("n", numero).param("m", matricule).param("sauf", sauf)
                .query(Boolean.class).single();
        if (pris) {
            throw conflit("Le matricule " + matricule + " est déjà attribué.");
        }
    }

    private String acronymeDe(UUID operateur) {
        return jdbc.sql("select acronyme from referentiel.operateur where id = :o and supprime_le is null")
                .param("o", operateur).query(String.class).optional().orElse(null);
    }

    /**
     * Numéro à retenir pour un matricule demandé. Un matricule complet ({@code ACRONYME-PROFIL-NUMÉRO}) est contrôlé en entier :
     * l'acronyme doit être celui de l'opérateur et le profil celui du compte, pas seulement le numéro. Rend {@code null} si
     * rien n'est demandé (le système attribue alors le numéro).
     */
    private static String numeroDuMatricule(String matricule, String numero, String acronyme, String profil) {
        String retenu = numero;
        if (matricule != null && !matricule.isBlank()) {
            String m = matricule.strip().toUpperCase(java.util.Locale.ROOT);
            java.util.regex.Matcher t = java.util.regex.Pattern.compile("^([A-Z0-9]+)-([A-Z]{2})-([0-9]{5,7})$").matcher(m);
            if (!t.matches()) {
                throw invalide("Le matricule doit suivre le format ACRONYME-PROFIL-NUMÉRO (numéro de 5 à 7 chiffres).");
            }
            if (acronyme != null && !t.group(1).equals(acronyme)) {
                throw invalide("L'acronyme du matricule doit être celui de l'opérateur (" + acronyme + ").");
            }
            if (!t.group(2).equals(profil)) {
                throw invalide("Le profil du matricule doit être celui du compte (" + profil + ").");
            }
            if (numero != null && !numero.equals(t.group(3))) {
                throw invalide("Le numéro du matricule ne correspond pas au numéro indiqué.");
            }
            retenu = t.group(3);
        }
        return retenu;
    }

    private Account lireSansPerimetre(UUID id) {
        return jdbc.sql(SELECT + " and c.id = :id").param("id", id).query(ComptesService::ligne).optional()
                .orElseThrow(ComptesService::introuvable);
    }

    /** Applique la règle de la base « puis-je gérer ce compte ? » là où elle ne tient pas lieu de garde-fou (données de la personne). */
    private void exigerAutorite(Acteur acteur, UUID id, String profilCible) {
        boolean autorise = jdbc.sql("select iam.acteur_autorise('GERER_COMPTE', :id, array[cast(:profil as char(2))])")
                .param("id", id).param("profil", profilCible).query(Boolean.class).single();
        if (!autorise) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", "Vous n'avez pas l'autorité de gérer ce compte.");
        }
    }

    private static void refuserSurSoi(Acteur acteur, UUID id) {
        if (acteur.compteId().equals(id)) {
            throw invalide("Vous ne pouvez pas faire cette opération sur votre propre compte.");
        }
    }

    private void poserMotif(String motif) {
        if (motif != null && !motif.isBlank()) {
            jdbc.sql("select set_config('app.motif', :m, true)").param("m", motif.strip()).query().singleValue();
        }
    }

    /**
     * Un e-mail appartient à une seule personne. Le refus désigne le compte qui l'utilise par son matricule, à condition que
     * l'appelant ait le droit de le voir (même périmètre que la liste des comptes) : sinon, rien ne révèle l'identifiant d'un
     * compte hors de sa portée.
     */
    private void verifierEmailLibre(Acteur acteur, String email, UUID sauf) {
        if (email == null || email.isBlank()) {
            return;
        }
        boolean pris = jdbc.sql("""
                        select exists (select 1 from iam.utilisateur where lower(email) = lower(:e) and supprime_le is null
                                          and (cast(:sauf as uuid) is null or id <> :sauf))
                        """)
                .param("e", email.strip()).param("sauf", sauf).query(Boolean.class).single();
        if (!pris) {
            return;
        }
        PorteeComptes.Condition portee = portees.de(acteur);
        String matricule = jdbc.sql("""
                        select c.matricule
                          from iam.compte c
                          join iam.utilisateur u on u.id = c.utilisateur_id
                          join iam.profil p on p.code = c.profil
                          join referentiel.operateur o on o.id = c.operateur_id
                         where lower(u.email) = lower(:e) and u.supprime_le is null and c.supprime_le is null
                           and (cast(:sauf as uuid) is null or u.id <> :sauf)
                           and (%s)
                         order by c.cree_le, c.id
                         limit 1
                        """.formatted(portee.sql()))
                .params(portee.params()).param("e", email.strip()).param("sauf", sauf)
                .query(String.class).optional().orElse(null);
        throw conflit(matricule != null
                ? "Cette adresse est déjà utilisée par le compte " + matricule + "."
                : "Cette adresse est déjà utilisée par une autre personne.");
    }

    private static String vide(String texte) {
        return texte == null || texte.isBlank() ? null : texte.strip();
    }

    private static Account ligne(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Account(rs.getObject("id", UUID.class), rs.getObject("utilisateur_id", UUID.class), rs.getString("matricule"),
                rs.getString("reference_compte"), rs.getString("numero"), rs.getString("profil"), rs.getString("profil_libelle"),
                rs.getObject("operateur_id", UUID.class), rs.getString("acronyme"), rs.getString("nom"), rs.getString("prenoms"),
                rs.getString("email"), rs.getString("telephone"), rs.getString("statut"),
                rs.getBoolean("doit_changer_mot_de_passe"),
                rs.getObject("derniere_connexion", java.time.OffsetDateTime.class), rs.getObject("cree_le", java.time.OffsetDateTime.class),
                rs.getObject("secteur_id", UUID.class), rs.getObject("lot_numero", Integer.class), rs.getString("sections"));
    }

    private static BusinessException introuvable() {
        return new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Compte introuvable.");
    }

    private static BusinessException invalide(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", message);
    }

    private static BusinessException conflit(String message) {
        return new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES", message);
    }
}
