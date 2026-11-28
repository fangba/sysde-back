-- ============================================================================
-- V25 — Logo des opérateurs et des organismes (en-tête des rapports)
-- ============================================================================
-- Le fichier est dans le stockage d'objets (StockageObjets) ; la table ne garde que de quoi le retrouver. La clé contient
-- l'empreinte du contenu : un nouveau logo est un nouveau fichier, l'ancien reste (les rapports déjà produits l'ont intégré).
-- L'empreinte sert aussi de version : un appareil ne retélécharge un logo que si elle change.
ALTER TABLE referentiel.operateur
    ADD COLUMN logo_cle       varchar(300),
    ADD COLUMN logo_type      varchar(20) CHECK (logo_type IN ('image/png', 'image/jpeg')),
    ADD COLUMN logo_empreinte char(64),
    ADD CONSTRAINT ck_operateur_logo CHECK (num_nonnulls(logo_cle, logo_type, logo_empreinte) IN (0, 3));

INSERT INTO util.parametre (cle, valeur, description) VALUES
  ('logo.taille_max_octets', '1048576', 'Taille maximale du logo d''un opérateur, en octets (1 Mio)');
